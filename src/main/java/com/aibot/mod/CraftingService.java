package com.aibot.mod;

import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.ResultContainer;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.block.Blocks;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 合成服务（异步分步版）：查配方 → 找材料 → 摆网格 → 取结果。
 * 合成前打开物品栏/工作台界面，每步点击间隔数个 tick，让玩家能看到合成过程。
 * 2×2 配方用随身合成格；3×3 配方自动找附近工作台。
 * 点击通过服务端 menu.clicked() 权威应用。全部在服务端线程执行。
 */
public final class CraftingService {
    private static final int CRAFTING_TABLE_RADIUS = 8;
    // 步间延迟用固定毫秒而非 tick：单机整合服务器跟着客户端帧率走，低帧率下 tick 会被拉长
    private static final int STEP_DELAY_MS = 200;

    private CraftingService() {}

    public static void craftAsync(ServerPlayer player, String itemId, int count, Consumer<String> done) {
        if (player == null) { done.accept("玩家不存在"); return; }

        Item item = resolveItem(itemId);
        if (item == null) { done.accept("未知物品: " + itemId + "（先用 lookup_item 查 ID）"); return; }

        var level = player.serverLevel();
        CraftingRecipe recipe = findUsableRecipe(player, level, item);
        if (recipe == null) {
            done.accept(item.getName(item.getDefaultInstance()).getString() + " 没有可用合成配方");
            return;
        }

        // 安全兜底：开工前先查材料是否足够（含原料链解析），不够直接回报，绝不摆半格
        int wantCount = Math.max(1, Math.min(count, 64));
        String report = checkMaterials(player, item, wantCount);
        if (report != null) {
            done.accept(report);
            return;
        }

        boolean needTable = isShaped3x3(recipe);
        AbstractContainerMenu menu;
        if (needTable) {
            if (!(player.containerMenu instanceof CraftingMenu)) {
                String err = openCraftingTable(player);
                if (!err.isEmpty()) { done.accept(err); return; }
            }
            menu = player.containerMenu;
            if (!(menu instanceof CraftingMenu)) { done.accept("工作台没打开"); return; }
        } else {
            menu = player.inventoryMenu;
            // 打开玩家物品栏界面，让主人看到合成过程
            try {
                var mc = net.minecraft.client.Minecraft.getInstance();
                mc.execute(() -> {
                    if (mc.player != null) {
                        mc.setScreen(new net.minecraft.client.gui.screens.inventory.InventoryScreen(mc.player));
                    }
                });
            } catch (Throwable ignored) {}
        }

        int gridW = needTable ? 3 : 2;
        int times = Math.max(1, Math.min(count, 64));
        String itemName = item.getName(item.getDefaultInstance()).getString();
        String successMsg = "已合成 " + itemName + " x" + times + (needTable ? "（工作台）" : "（随身合成）");

        // 记录是否有材料缺失，避免假成功
        MissingHolder missing = new MissingHolder();
        List<Runnable> steps = buildSteps(player, menu, recipe, gridW, times, missing);
        java.util.function.Supplier<String> msgProvider = () -> missing.failed
                ? "材料不够或材料不对（缺 " + (missing.missingName == null ? "材料" : missing.missingName) + "）"
                : successMsg;
        runSteps(player.getServer(), steps, msgProvider, msg -> {
            closeMenus(player);
            done.accept(msg);
        });
    }

    /** 完成后自动退出合成界面（箱子/工作台走服务端关闭；随身合成关客户端物品栏） */
    private static void closeMenus(ServerPlayer player) {
        try {
            if (player.containerMenu != player.inventoryMenu) {
                player.closeContainer();
            }
        } catch (Throwable ignored) {}
        try {
            var mc = net.minecraft.client.Minecraft.getInstance();
            mc.execute(() -> {
                if (mc.screen != null) mc.setScreen(null);
            });
        } catch (Throwable ignored) {}
    }

    /** 异步执行期间记录第一个缺失材料名 */
    private static final class MissingHolder {
        volatile String missingName;
        volatile boolean failed;
    }

    /** 构造分步点击序列（先摆材料，再取结果，重复 times 次） */
    private static List<Runnable> buildSteps(ServerPlayer player, AbstractContainerMenu menu, CraftingRecipe recipe, int gridW, int times, MissingHolder missing) {
        CraftingContainer grid = null;
        ResultContainer result = null;
        for (Slot s : menu.slots) {
            if (grid == null && s.container instanceof CraftingContainer cc) grid = cc;
            if (result == null && s.container instanceof ResultContainer rc) result = rc;
            if (grid != null && result != null) break;
        }
        List<Runnable> steps = new ArrayList<>();
        if (grid == null || result == null) return steps;

        int[] gridSlotByPos = new int[gridW * gridW];
        java.util.Arrays.fill(gridSlotByPos, -1);
        int resultSlot = -1;
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot s = menu.slots.get(i);
            if (s.container == grid && s.getContainerSlot() < gridSlotByPos.length) {
                gridSlotByPos[s.getContainerSlot()] = i;
            } else if (s.container == result) {
                resultSlot = i;
            }
        }

        List<Ingredient> ingredients = recipe.getIngredients();
        boolean shapeless = recipe instanceof net.minecraft.world.item.crafting.ShapelessRecipe;
        int w;
        if (!shapeless) {
            w = ((net.minecraft.world.item.crafting.ShapedRecipe) recipe).getWidth();
        } else {
            w = ingredients.size();
        }

        for (int t = 0; t < times; t++) {
            for (int i = 0; i < ingredients.size(); i++) {
                Ingredient ing = ingredients.get(i);
                if (ing.isEmpty()) continue;
                final int gridSlot = shapeless
                        ? gridSlotByPos[i]
                        : gridSlotByPos[(i / w) * gridW + (i % w)];
                final Ingredient fin = ing;
                final MissingHolder fmiss = missing;
                if (gridSlot < 0) continue;
                steps.add(() -> {
                    int invSlot = findInvSlot(menu, player, fin);
                    if (invSlot >= 0) {
                        click(player, menu, invSlot, 0, ClickType.PICKUP);  // 拿起整叠
                        click(player, menu, gridSlot, 1, ClickType.PICKUP); // 右键放 1 个
                        click(player, menu, invSlot, 0, ClickType.PICKUP);  // 余量放回背包
                    } else {
                        fmiss.failed = true;
                        if (fmiss.missingName == null) fmiss.missingName = ingItemName(fin);
                    }
                });
            }
            if (resultSlot >= 0) {
                final int rs = resultSlot;
                final MissingHolder fmiss2 = missing;
                steps.add(() -> {
                    if (fmiss2.failed) return; // 中途缺料：绝不取走半成品的合成结果（如 3木板→半砖）
                    click(player, menu, rs, 0, ClickType.QUICK_MOVE);
                });
            }
        }
        return steps;
    }

    /** 服务端权威点击（1.20.1 服务端处理容器点击就是调 menu.clicked；button=1 表示右键） */
    private static void click(ServerPlayer player, AbstractContainerMenu menu, int slotId, int button, ClickType type) {
        menu.clicked(slotId, button, type, player);
    }

    /** 原料链提示：缺某物 → 递归拆到原料（如 木板→原木）。供建房预检复用 */
    public static String materialHint(ServerPlayer player, Item item, int count) {
        Map<String, Integer> gather = new java.util.LinkedHashMap<>();
        java.util.Set<Item> visited = new java.util.HashSet<>();
        resolveRaw(player, player.serverLevel(), item, count, gather, visited, 1);
        if (gather.isEmpty()) return item.getName(item.getDefaultInstance()).getString() + " x" + count;
        StringBuilder sb = new StringBuilder("需获取 ");
        boolean first = true;
        for (var e : gather.entrySet()) {
            if (!first) sb.append("、");
            first = false;
            sb.append(e.getKey()).append(" x").append(e.getValue());
        }
        return sb.toString();
    }

    /** 开工前材料预检：返回 null=材料够；否则返回"缺什么+需获取什么原料"的报告 */
    private static String checkMaterials(ServerPlayer player, Item target, int count) {
        var level = player.serverLevel();
        int have = inventoryCount(player, target);
        int shortAmt = count - have;
        if (shortAmt <= 0) return null;

        Map<String, Integer> missing = new java.util.LinkedHashMap<>(); // 直接缺的材料
        Map<String, Integer> gather = new java.util.LinkedHashMap<>();  // 原料链最终要获取的
        Set<Item> visited = new java.util.HashSet<>();

        CraftingRecipe r = findAnyRecipe(level, target);
        if (r == null) {
            gather.put(itemName(target), shortAmt);
        } else {
            int perCraft = r.getResultItem(level.registryAccess()).getCount();
            int crafts = (shortAmt + perCraft - 1) / perCraft;
            Map<Item, Integer> ingCounts = ingredientCounts(r);
            for (var e : ingCounts.entrySet()) {
                int need = e.getValue() * crafts;
                int haveIng = inventoryCount(player, e.getKey());
                if (need > haveIng) {
                    missing.put(itemName(e.getKey()), need - haveIng);
                }
                resolveRaw(player, level, e.getKey(), need, gather, visited, 1);
            }
        }

        if (missing.isEmpty() && gather.isEmpty()) return null;
        StringBuilder sb = new StringBuilder("无法合成 " + itemName(target));
        if (!missing.isEmpty()) {
            sb.append("：缺");
            boolean first = true;
            for (var e : missing.entrySet()) {
                if (!first) sb.append("、");
                first = false;
                sb.append(" ").append(e.getKey()).append(e.getValue() > 1 ? "x" + e.getValue() : "");
            }
        }
        if (!gather.isEmpty()) {
            sb.append("。需先获取");
            boolean first = true;
            for (var e : gather.entrySet()) {
                if (!first) sb.append("、");
                first = false;
                sb.append(" ").append(e.getKey()).append("x").append(e.getValue());
            }
            sb.append(" 以制造");
        }
        return sb.toString();
    }

    /** 递归解析原料链：材料 m 缺 need 个 → 它有没有配方？有则继续拆它的材料，没有则计入 gather */
    private static void resolveRaw(ServerPlayer player, net.minecraft.world.level.Level level, Item m, int need,
                                   Map<String, Integer> gather, Set<Item> visited, int depth) {
        if (depth > 6 || !visited.add(m)) return;
        int have = inventoryCount(player, m);
        int shortAmt = need - have;
        if (shortAmt <= 0) return;
        CraftingRecipe r = findAnyRecipe(level, m);
        if (r == null) {
            gather.merge(itemName(m), shortAmt, Integer::sum);
            return;
        }
        int perCraft = r.getResultItem(level.registryAccess()).getCount();
        int crafts = (shortAmt + perCraft - 1) / perCraft;
        for (var e : ingredientCounts(r).entrySet()) {
            resolveRaw(player, level, e.getKey(), e.getValue() * crafts, gather, visited, depth + 1);
        }
    }

    /** 配方各材料需要几份（按格数统计） */
    private static Map<Item, Integer> ingredientCounts(CraftingRecipe r) {
        Map<Item, Integer> map = new java.util.LinkedHashMap<>();
        for (Ingredient ing : r.getIngredients()) {
            if (ing.isEmpty()) continue;
            ItemStack[] arr = ing.getItems();
            if (arr.length == 0 || arr[0].isEmpty()) continue;
            map.merge(arr[0].getItem(), 1, Integer::sum);
        }
        return map;
    }

    /** 背包里某物品的总数量 */
    private static int inventoryCount(ServerPlayer player, Item item) {
        var inv = player.getInventory();
        int total = 0;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && st.getItem() == item) total += st.getCount();
        }
        return total;
    }

    /** 任意配方（不做材料可用性筛选） */
    private static CraftingRecipe findAnyRecipe(net.minecraft.world.level.Level level, Item item) {
        for (CraftingRecipe r : level.getRecipeManager().getAllRecipesFor(RecipeType.CRAFTING)) {
            if (r.getResultItem(level.registryAccess()).getItem() == item) return r;
        }
        return null;
    }

    private static String itemName(Item item) {
        return item.getName(item.getDefaultInstance()).getString();
    }

    /** 在玩家背包里找第一个匹配该材料的槽位（每格放1个，可重复用同一槽） */
    private static int findInvSlot(AbstractContainerMenu menu, ServerPlayer player, Ingredient ing) {
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot s = menu.slots.get(i);
            if (s.container != player.getInventory()) continue;
            ItemStack st = s.getItem();
            if (!st.isEmpty() && ing.test(st)) return i;
        }
        return -1;
    }

    /** 用后台线程按间隔逐步投递到服务端线程执行（每步间隔让过程可见） */
    private static void runSteps(MinecraftServer server, List<Runnable> steps,
                                 java.util.function.Supplier<String> msgProvider, Consumer<String> done) {
        Thread th = new Thread(() -> {
            try {
                for (Runnable step : steps) {
                    Thread.sleep(STEP_DELAY_MS);
                    server.execute(step);
                }
                Thread.sleep(STEP_DELAY_MS);
                server.execute(() -> done.accept(msgProvider.get()));
            } catch (InterruptedException ignored) {}
        });
        th.setDaemon(true);
        th.start();
    }

    /** 找附近工作台并在服务端打开菜单 */
    private static String openCraftingTable(ServerPlayer player) {
        BlockPos pos = findNearbyBlock(player, Blocks.CRAFTING_TABLE, CRAFTING_TABLE_RADIUS);
        if (pos == null) return "附近 " + CRAFTING_TABLE_RADIUS + " 格内没有工作台，先放一个";
        var provider = player.serverLevel().getBlockState(pos).getMenuProvider(player.serverLevel(), pos);
        if (provider == null) return "该方块无法打开";
        player.openMenu(provider);
        return "";
    }

    private static BlockPos findNearbyBlock(ServerPlayer player, net.minecraft.world.level.block.Block block, int radius) {
        BlockPos origin = player.blockPosition();
        var level = player.serverLevel();
        for (int dx = -radius; dx <= radius; dx++)
            for (int dy = -radius; dy <= radius; dy++)
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    if (level.getBlockState(pos).is(block)) return pos;
                }
        return null;
    }

    /** 选配方：全材料都有 → 直接用；都缺 → 选"缺的材料能靠合成链补上"的最优配方（避免报误导性缺料） */
    private static CraftingRecipe findUsableRecipe(ServerPlayer player, net.minecraft.world.level.Level level, Item item) {
        CraftingRecipe best = null;
        int bestScore = Integer.MIN_VALUE;
        for (CraftingRecipe r : level.getRecipeManager().getAllRecipesFor(RecipeType.CRAFTING)) {
            if (r.getResultItem(level.registryAccess()).getItem() != item) continue;
            int score = 0;
            boolean allHave = true;
            for (Ingredient ing : r.getIngredients()) {
                if (ing.isEmpty()) continue;
                if (hasIngredient(player, ing)) {
                    score += 10;                       // 材料现成
                } else {
                    allHave = false;
                    score += ingredientHasRecipe(level, ing) ? 5 : 0;  // 能合成补 → 加分；死路 → 0
                }
            }
            if (allHave) return r;
            if (score > bestScore) {
                bestScore = score;
                best = r;
            }
        }
        return best;
    }

    /** 该材料的任意变体是否有一条合成配方（即能通过合成链获得） */
    private static boolean ingredientHasRecipe(net.minecraft.world.level.Level level, Ingredient ing) {
        for (ItemStack st : ing.getItems()) {
            if (!st.isEmpty() && findAnyRecipe(level, st.getItem()) != null) return true;
        }
        return false;
    }

    private static boolean hasIngredient(ServerPlayer player, Ingredient ing) {
        var inv = player.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            if (ing.test(inv.getItem(i))) return true;
        }
        return false;
    }

    /** 有序配方且尺寸超过 2×2 才需要工作台；无序配方永远用随身合成 */
    private static boolean isShaped3x3(CraftingRecipe recipe) {
        if (recipe instanceof net.minecraft.world.item.crafting.ShapedRecipe sr) {
            return sr.getWidth() > 2 || sr.getHeight() > 2;
        }
        return false;
    }

    private static String ingItemName(Ingredient ing) {
        for (ItemStack st : ing.getItems()) {
            if (!st.isEmpty()) return st.getItem().getName(st).getString();
        }
        return "材料";
    }

    /** 解析物品名：中英词典（中文名）→ 注册ID → minecraft:前缀 → 英文path → 显示名包含匹配 */
    private static Item resolveItem(String name) {
        if (name == null || name.isBlank()) return null;
        String t = name.trim().toLowerCase();
        // 1) 中英词典：写中文（如 石镐/圆石/木棍）自动映射为 ID
        String mapped = TranslationDictionary.translateItem(name);
        if (mapped != null && mapped.contains(":")) {
            Item dict = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse(mapped));
            if (dict != null && dict != Items.AIR) return dict;
        }
        // 2) 注册ID（含 minecraft: 前缀）
        if (t.contains(":")) {
            Item it = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse(t));
            if (it != null && it != Items.AIR) return it;
        }
        Item prefixed = ForgeRegistries.ITEMS.getValue(ResourceLocation.tryParse("minecraft:" + t));
        if (prefixed != null && prefixed != Items.AIR) return prefixed;
        // 3) 英文 path 精确匹配
        for (var e : ForgeRegistries.ITEMS.getEntries()) {
            if (e.getKey().location().getPath().equals(t)) return e.getValue();
        }
        // 4) 显示名包含匹配（兜底）
        for (var e : ForgeRegistries.ITEMS.getEntries()) {
            String dn = e.getValue().getName(e.getValue().getDefaultInstance()).getString().toLowerCase();
            if (dn.contains(t)) return e.getValue();
        }
        return null;
    }
}
