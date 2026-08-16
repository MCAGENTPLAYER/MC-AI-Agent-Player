package com.aibot.mod.task;

import com.aibot.mod.AiBotMod;
import com.aibot.mod.ConversationLogger;
import com.aibot.mod.entity.AiBotEntity;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.*;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.*;

/**
 * 合成任务 — 简化版
 * <p>
 * 只使用背包材料：材料够就合成，不够直接回报"缺什么、缺多少"。
 * 不找箱子、不找玩家要材料（找箱子/找玩家功能已删除）。
 */
public class CraftTask extends BaseTask {

    // ==================== 主状态 ====================
    private enum MainState { RESOLVE, CRAFT_RUN, DONE, FAILED }

    // ==================== 配方节点（用于解析依赖树） ====================
    static class CraftStep {
        String itemId;
        String displayName;
        int countNeeded;              // 本步需要提供的数量（缺口模型）
        int craftTimes = 1;           // 需要合成几次
        boolean isRawMaterial;        // true = 不可再分解（无配方的基础材料）
        Recipe<?> recipe;             // 合成配方（raw material 时为 null）
        List<CraftStep> ingredients = new ArrayList<>();

        CraftStep(String itemId, int countNeeded) {
            this.itemId = itemId;
            this.countNeeded = countNeeded;
            Item item = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse(itemId));
            this.displayName = item != null ? item.getName(new ItemStack(item)).getString() : itemId;
        }
    }

    // ==================== 输入参数 ====================
    private final String targetItemId;
    private final int targetCount;

    // ==================== 运行时状态 ====================
    private MainState mainState = MainState.RESOLVE;
    private int craftIndex = 0;
    private int resolveCount = 0;

    private CraftStep rootStep;
    private List<CraftStep> craftPlan = new ArrayList<>();
    private Map<String, Integer> inventorySnapshot = new HashMap<>();
    private ServerLevel cachedLevel = null;
    private final Map<String, Integer> resolveMissing = new LinkedHashMap<>();

    private static final int MAX_RESOLVE_COUNT = 5;   // 重解析上限，防无限循环

    public CraftTask(String targetItemId, int targetCount) {
        this.targetItemId = targetItemId;
        this.targetCount = Math.max(1, targetCount);
    }

    @Override
    public String getName() {
        Item item = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse(targetItemId));
        if (item != null) return "合成: " + item.getName(new ItemStack(item)).getString() + " x" + targetCount;
        return "合成: " + targetItemId + " x" + targetCount;
    }

    // ================================================================
    //  主 tick
    // ================================================================

    @Override
    public void tick(AiBotEntity bot) {
        if (!(bot.level() instanceof ServerLevel sl)) return;
        cachedLevel = sl;
        tickCount++;

        switch (mainState) {
            case RESOLVE -> tickResolve(bot);
            case CRAFT_RUN -> tickCraftRun(bot);
        }
    }

    // ================================================================
    //  RESOLVE — 解析配方树，检查材料是否足够
    // ================================================================

    private void tickResolve(AiBotEntity bot) {
        // 1. 解析目标物品 ID
        String resolvedId = resolveItemId(targetItemId);
        if (resolvedId == null) {
            fail("未知物品: " + targetItemId);
            mainState = MainState.FAILED;
            return;
        }

        // 2. 拍摄背包快照
        snapshotInventory(bot);
        Map<String, Integer> avail = new HashMap<>(inventorySnapshot);

        // 3. 递归解析配方树（缺口模型：先用库存/中间产物，不够才合缺口）
        resolveMissing.clear();
        rootStep = new CraftStep(resolvedId, targetCount);
        resolveRecipeTree(rootStep, 0, avail);

        // 4. 铺平为执行顺序（基础 → 高级）
        craftPlan.clear();
        flattenCraftPlan(rootStep, craftPlan);

        // 5. 检查缺失的基础材料（去重合并）
        List<String> missing = formatMissing(resolveMissing);
        if (!missing.isEmpty()) {
            String names = missing.stream().reduce((a, b) -> a + ", " + b).orElse("");
            fail("合成材料不足，缺少: " + names);
            mainState = MainState.FAILED;
            return;
        }

        // 6. 材料够，进入合成
        if (craftPlan.isEmpty()) {
            // 无可合成步骤（目标本身就是背包已有物品），检查产出
            int have = countItemInInv(bot, rootStep.itemId);
            if (have >= targetCount) {
                complete();
                mainState = MainState.DONE;
            } else {
                fail("材料足够但无合成配方");
                mainState = MainState.FAILED;
            }
            return;
        }
        craftIndex = 0;
        mainState = MainState.CRAFT_RUN;
    }

    /**
     * 递归解析配方（缺口供需模型）。
     * 本步需提供 countNeeded 个 itemId：库存/已产出够就直接用；不够才合成缺口（递归补齐配料）。
     * avail 在递归中就地维护（消耗配料、产出成品），供兄弟节点共享。
     */
    private boolean resolveRecipeTree(CraftStep step, int depth, Map<String, Integer> avail) {
        if (depth > 10) return false;
        Item targetItem = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse(step.itemId));
        if (targetItem == null) return false;

        // 已有库存足够 → 直接用，无需合成
        int have = avail.getOrDefault(step.itemId, 0);
        if (have >= step.countNeeded) {
            avail.put(step.itemId, have - step.countNeeded);
            step.recipe = null;
            step.isRawMaterial = true;
            return false;
        }
        avail.put(step.itemId, 0);
        int deficit = step.countNeeded - have;

        // 选配方：同一产物有多个配方时，选背包材料能凑齐（缺失最少）的那个
        List<Recipe<?>> candidates = recipesProducing(targetItem);
        if (candidates.isEmpty()) {
            step.isRawMaterial = true;
            resolveMissing.merge(step.itemId, deficit, Integer::sum);
            return false;
        }
        step.recipe = candidates.get(0);
        long bestCost = Long.MAX_VALUE;
        for (Recipe<?> cand : candidates) {
            int outCount = Math.max(1, cand.getResultItem(cachedLevel.registryAccess()).getCount());
            int cNeeded = (deficit + outCount - 1) / outCount;
            Map<String, Integer> copy = new HashMap<>(avail);
            long cost = evalRecipeCost(cand, cNeeded, copy, 0);
            if (cost < bestCost) {
                bestCost = cost;
                step.recipe = cand;
            }
        }
        AiBotMod.LOGGER.info("[CraftTask] RESOLVE {}: deficit={} candidates={} picked={} (cost={})", step.itemId, deficit, candidates.size(), step.recipe.getId(), bestCost);

        int outputCount = Math.max(1, step.recipe.getResultItem(cachedLevel.registryAccess()).getCount());
        int craftsNeeded = (deficit + outputCount - 1) / outputCount; // 向上取整
        step.craftTimes = craftsNeeded;

        for (Ingredient ing : step.recipe.getIngredients()) {
            if (ing == Ingredient.EMPTY) continue;
            ItemStack[] variants = ing.getItems();
            if (variants.length == 0) continue;

            // 配料多变体（如"任意木板"）时，优先选当前可用（库存/中间产物）里已有的变体
            ItemStack chosen = pickVariant(variants, avail);
            String ingId = ForgeRegistries.ITEMS.getKey(chosen.getItem()).toString();
            int perCraftUsage = Math.max(1, chosen.getCount());
            AiBotMod.LOGGER.info("[CraftTask] RESOLVE {}: ing variants={} first={} chosen={} perCraft={}", step.itemId, variants.length, ForgeRegistries.ITEMS.getKey(variants[0].getItem()), ingId, perCraftUsage);

            CraftStep child = new CraftStep(ingId, craftsNeeded * perCraftUsage);
            resolveRecipeTree(child, depth + 1, avail);
            step.ingredients.add(child);
        }

        // 产出成品并扣掉本步消耗的缺口
        avail.merge(step.itemId, craftsNeeded * outputCount, Integer::sum);
        avail.put(step.itemId, avail.getOrDefault(step.itemId, 0) - deficit);
        return true;
    }

    /** 从多变体里选当前可用数量最多的（其次第一个），保证与缺口模型一致 */
    private ItemStack pickVariant(ItemStack[] variants, Map<String, Integer> avail) {
        ItemStack best = variants[0];
        int bestCount = avail.getOrDefault(ForgeRegistries.ITEMS.getKey(best.getItem()).toString(), 0);
        for (ItemStack v : variants) {
            int c = avail.getOrDefault(ForgeRegistries.ITEMS.getKey(v.getItem()).toString(), 0);
            if (c > bestCount) {
                best = v;
                bestCount = c;
            }
        }
        return best;
    }

    /** 缺失材料格式化（按物品名去重合并） */
    private List<String> formatMissing(Map<String, Integer> missingMap) {
        List<String> missing = new ArrayList<>();
        for (var e : missingMap.entrySet()) {
            Item item = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse(e.getKey()));
            String name = item != null ? item.getName(new ItemStack(item)).getString() : e.getKey();
            missing.add(name + " x" + e.getValue());
        }
        return missing;
    }

    /** 产出指定物品的所有合成配方 */
    private List<Recipe<?>> recipesProducing(Item targetItem) {
        List<Recipe<?>> list = new ArrayList<>();
        for (Recipe<?> r : cachedLevel.getRecipeManager().getRecipes()) {
            if (r.getType() != RecipeType.CRAFTING) continue;
            if (r.getResultItem(cachedLevel.registryAccess()).getItem() == targetItem) list.add(r);
        }
        return list;
    }

    /**
     * 评估按某配方合成 craftsNeeded 次时的缺失材料数（就地修改 avail：先消耗配料、再产出成品）。
     * 配料不够时递归尝试用背包/中间产物合成补齐（深度受限防环）。
     */
    private int evalRecipeCost(Recipe<?> recipe, int craftsNeeded, Map<String, Integer> avail, int depth) {
        if (depth > 6) return Integer.MAX_VALUE / 2;
        int shortfall = 0;
        int outputCount = Math.max(1, recipe.getResultItem(cachedLevel.registryAccess()).getCount());

        for (Ingredient ing : recipe.getIngredients()) {
            if (ing == Ingredient.EMPTY) continue;
            ItemStack[] variants = ing.getItems();
            if (variants.length == 0) continue;

            ItemStack chosen = variants[0];
            for (ItemStack v : variants) {
                String vid = ForgeRegistries.ITEMS.getKey(v.getItem()).toString();
                if (avail.getOrDefault(vid, 0) > 0) { chosen = v; break; }
            }
            String ingId = ForgeRegistries.ITEMS.getKey(chosen.getItem()).toString();
            int perCraft = Math.max(1, chosen.getCount());
            int need = craftsNeeded * perCraft;
            int have = avail.getOrDefault(ingId, 0);
            int use = Math.min(have, need);
            avail.put(ingId, have - use);
            int deficit = need - use;
            if (deficit > 0) {
                int covered = evalProduce(ingId, deficit, avail, depth + 1);
                shortfall += Math.max(0, deficit - covered);
            }
        }

        ItemStack out = recipe.getResultItem(cachedLevel.registryAccess());
        String outId = ForgeRegistries.ITEMS.getKey(out.getItem()).toString();
        avail.merge(outId, craftsNeeded * outputCount, Integer::sum);
        return shortfall;
    }

    /** 尝试用合成补齐 need 个 itemId；仅当某候选配方完全可行时采纳（消耗原料并产出），返回覆盖数量 */
    private int evalProduce(String itemId, int need, Map<String, Integer> avail, int depth) {
        if (depth > 8) return 0;
        Item targetItem = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse(itemId));
        if (targetItem == null) return 0;
        List<Recipe<?>> candidates = recipesProducing(targetItem);
        if (candidates.isEmpty()) return 0;

        for (Recipe<?> r : candidates) {
            int outputCount = Math.max(1, r.getResultItem(cachedLevel.registryAccess()).getCount());
            int craftsNeeded = (need + outputCount - 1) / outputCount;
            Map<String, Integer> copy = new HashMap<>(avail);
            int missing = evalRecipeCost(r, craftsNeeded, copy, depth + 1);
            if (missing == 0) {
                avail.clear();
                avail.putAll(copy);
                return Math.min(need, craftsNeeded * outputCount);
            }
        }
        return 0;
    }

    /** 按依赖顺序铺平（先合成基础材料） */
    private void flattenCraftPlan(CraftStep step, List<CraftStep> plan) {
        for (CraftStep ing : step.ingredients) flattenCraftPlan(ing, plan);
        if (!step.isRawMaterial && step.recipe != null) plan.add(step);
    }

    /** 解析物品 ID（minecraft:xxx / 简写 / 模糊匹配） */
    private String resolveItemId(String input) {
        if (input == null || input.isEmpty()) return null;
        if (input.contains(":")) {
            return ForgeRegistries.ITEMS.containsKey(ResourceLocation.tryParse(input)) ? input : null;
        }
        String prefixed = "minecraft:" + input;
        if (ForgeRegistries.ITEMS.containsKey(ResourceLocation.tryParse(prefixed))) return prefixed;
        for (var entry : ForgeRegistries.ITEMS.getEntries()) {
            if (entry.getKey().location().getPath().equals(input))
                return entry.getKey().location().toString();
        }
        return null;
    }

    // ================================================================
    //  CRAFT_RUN — 按计划依次执行合成
    // ================================================================

    private void tickCraftRun(AiBotEntity bot) {
        // 全部合成步骤完成
        if (craftIndex >= craftPlan.size()) {
            int have = countItemInInv(bot, rootStep.itemId);
            if (have >= targetCount) {
                say(bot, rootStep.displayName + " x" + targetCount + " 合成完成！");
                ConversationLogger.logBotCommand("CraftTask 成功: " + rootStep.itemId + " x" + targetCount);
                complete();
                mainState = MainState.DONE;
            } else {
                // 产出不足（可能背包满丢物品），重新解析
                resolveCount++;
                if (resolveCount > MAX_RESOLVE_COUNT) {
                    fail("合成未完成，产出不足（背包可能已满）");
                    mainState = MainState.FAILED;
                    return;
                }
                ConversationLogger.logBotCommand("CraftTask 产出不足(" + have + "/" + targetCount + ")，重新解析");
                mainState = MainState.RESOLVE;
            }
            return;
        }

        CraftStep step = craftPlan.get(craftIndex);
        Recipe<?> recipe = step.recipe;
        if (recipe == null) { craftIndex++; return; }

        // 按缺口数量循环合成
        for (int t = 0; t < step.craftTimes; t++) {
            // 检查材料是否足够（可能上一轮消耗后不足）
            if (!hasAllIngredients(bot, recipe)) {
                // 材料不足，回到解析（会给出准确缺料或重试）
                resolveCount++;
                if (resolveCount > MAX_RESOLVE_COUNT) {
                    fail("合成材料不足");
                    mainState = MainState.FAILED;
                    return;
                }
                ConversationLogger.logBotCommand("CraftTask 材料不足，重新解析");
                mainState = MainState.RESOLVE;
                return;
            }

            // 消耗材料并产出成品
            if (!doOneCraft(bot, recipe)) {
                // 合成失败（材料匹配异常），跳过该步骤
                ConversationLogger.logBotCommand("CraftTask 合成失败: " + step.itemId);
                break;
            }
        }
        setStatus(bot, "合成 " + step.displayName);
        craftIndex++;
    }

    // ================================================================
    //  合成辅助方法（直接操作背包）
    // ================================================================

    /** 检查配方所有材料是否足够 */
    private boolean hasAllIngredients(AiBotEntity bot, Recipe<?> recipe) {
        for (Ingredient ing : recipe.getIngredients()) {
            if (ing == Ingredient.EMPTY) continue;
            boolean ok = false;
            for (int i = 0; i < bot.getInventory().getContainerSize(); i++) {
                ItemStack s = bot.getInventory().getItem(i);
                if (!s.isEmpty() && ing.test(s)) { ok = true; break; }
            }
            if (!ok) return false;
        }
        return true;
    }

    /** 执行一次合成（消耗材料 + 产出成品） */
    private boolean doOneCraft(AiBotEntity bot, Recipe<?> recipe) {
        ItemStack result = recipe.getResultItem(cachedLevel.registryAccess());
        if (result.isEmpty()) return false;

        // 消耗材料
        for (Ingredient ing : recipe.getIngredients()) {
            if (ing == Ingredient.EMPTY) continue;
            boolean consumed = false;
            for (int i = 0; i < bot.getInventory().getContainerSize(); i++) {
                ItemStack s = bot.getInventory().getItem(i);
                if (!s.isEmpty() && ing.test(s)) {
                    s.shrink(1);
                    if (s.isEmpty()) bot.getInventory().setItem(i, ItemStack.EMPTY);
                    consumed = true;
                    break;
                }
            }
            if (!consumed) return false;
        }

        // 产出成品
        ItemStack output = result.copy();
        ItemStack remaining = output.copy();
        for (int j = 0; j < bot.getInventory().getContainerSize() && !remaining.isEmpty(); j++) {
            ItemStack slot = bot.getInventory().getItem(j);
            if (slot.isEmpty()) {
                bot.getInventory().setItem(j, remaining.copy());
                remaining.setCount(0);
            } else if (ItemStack.isSameItemSameTags(slot, remaining)) {
                int space = slot.getMaxStackSize() - slot.getCount();
                if (space > 0) {
                    int add = Math.min(space, remaining.getCount());
                    slot.grow(add);
                    remaining.shrink(add);
                }
            }
        }
        return true;
    }

    /** 统计背包中某物品数量 */
    private int countItemInInv(AiBotEntity bot, String itemId) {
        Item item = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse(itemId));
        if (item == null) return 0;
        int c = 0;
        for (int i = 0; i < bot.getInventory().getContainerSize(); i++) {
            ItemStack s = bot.getInventory().getItem(i);
            if (s.is(item)) c += s.getCount();
        }
        return c;
    }

    /** 拍摄背包快照 */
    private void snapshotInventory(AiBotEntity bot) {
        inventorySnapshot.clear();
        for (int i = 0; i < bot.getInventory().getContainerSize(); i++) {
            ItemStack s = bot.getInventory().getItem(i);
            if (!s.isEmpty()) {
                String id = ForgeRegistries.ITEMS.getKey(s.getItem()).toString();
                inventorySnapshot.merge(id, s.getCount(), Integer::sum);
            }
        }
    }
}
