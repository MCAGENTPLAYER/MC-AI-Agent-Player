package com.aibot.mod.task;

import com.aibot.mod.AiBotMod;
import com.aibot.mod.ConversationLogger;
import com.aibot.mod.entity.AiBotEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.item.*;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.*;

public class ChestSorterTask extends BaseTask {

    // === 状态 ===
    private enum Phase { SCAN, EXECUTE, COMPLETED }

    private Phase phase = Phase.SCAN;

    // 箱子数据
    private final List<ChestInfo> chests = new ArrayList<>();

    // 执行队列
    private final Queue<MoveAction> moveQueue = new LinkedList<>();
    private MoveAction currentMove = null;
    private final Map<Item, Integer> holdBuffer = new HashMap<>();
    private int navStuckTicks = 0;
    private double lastNavDist = 0;

    // 导航状态
    private boolean atTarget = false;

    // 统计
    private int totalActions = 0;
    private int completedActions = 0;

    private static final int SCAN_RANGE = 32;

    // ==================== 数据类 ====================

    private static class ChestInfo {
        BlockPos pos;
        final Map<Item, Integer> contents = new LinkedHashMap<>();

        ChestInfo(BlockPos pos) { this.pos = pos; }
    }

    private static class MoveAction {
        BlockPos from;
        BlockPos to;
        Item item;
        int count;
        String displayName;
        boolean isMerge;

        MoveAction(BlockPos from, BlockPos to, Item item, int count, String displayName, boolean isMerge) {
            this.from = from;
            this.to = to;
            this.item = item;
            this.count = count;
            this.displayName = displayName;
            this.isMerge = isMerge;
        }
    }

    // ==================== 物品分类 ====================

    private enum Category { FOOD, ARMOR, TOOL, MATERIAL }
    private static final String[] CAT_NAMES = {"食物/作物", "盔甲", "工具/武器", "材料"};
    private static final String[] CAT_ICONS = {"🍎", "🛡️", "⛏️", "🧱"};

    private Category categorizeItem(Item item) {
        if (item instanceof ArmorItem) return Category.ARMOR;
        if (item instanceof TieredItem || item instanceof SwordItem
            || item instanceof ShearsItem || item instanceof FishingRodItem
            || item instanceof FlintAndSteelItem || item instanceof ShieldItem)
            return Category.TOOL;
        if (item.isEdible()) return Category.FOOD;
        return Category.MATERIAL;
    }

    private String categoryName(Category cat) {
        return CAT_NAMES[cat.ordinal()];
    }

    // ==================== 状态机主循环 ====================

    @Override
    public String getName() { return "箱子整理"; }

    @Override
    public void tick(AiBotEntity bot) {
        if (!(bot.level() instanceof net.minecraft.server.level.ServerLevel)) return;

        tickCount++;

        switch (phase) {
            case SCAN -> handleScan(bot);
            case EXECUTE -> handleExecute(bot);
        }
    }

    // ==================== 扫描阶段 ====================

    private void handleScan(AiBotEntity bot) {
        say(bot, "开始扫描周围箱子...");
        chests.clear();

        BlockPos center = bot.blockPosition();
        for (int dx = -SCAN_RANGE; dx <= SCAN_RANGE; dx++) {
            for (int dy = -8; dy <= 8; dy++) {
                for (int dz = -SCAN_RANGE; dz <= SCAN_RANGE; dz++) {
                    BlockPos pos = center.offset(dx, dy, dz);
                    BlockEntity be = bot.level().getBlockEntity(pos);
                    if (be instanceof ChestBlockEntity || be instanceof BarrelBlockEntity) {
                        Container container = (Container) be;
                        ChestInfo info = new ChestInfo(pos);
                        // 读取物品
                        for (int i = 0; i < container.getContainerSize(); i++) {
                            ItemStack stack = container.getItem(i);
                            if (!stack.isEmpty()) {
                                info.contents.merge(stack.getItem(), stack.getCount(), Integer::sum);
                            }
                        }
                        chests.add(info);
                    }
                }
            }
        }

        if (chests.isEmpty()) {
            phase = Phase.COMPLETED;
            fail("附近 32 格内没有找到箱子");
            say(bot, "附近没有找到箱子");
            return;
        }

        say(bot, "找到 " + chests.size() + " 个箱子，开始分析...");

        // 统计总物品
        int totalItems = 0;
        for (ChestInfo ci : chests) {
            for (int c : ci.contents.values()) totalItems += c;
        }
        say(bot, "共 " + totalItems + " 个物品");

        // 规划动作
        planActions(bot);

        if (moveQueue.isEmpty()) {
            phase = Phase.COMPLETED;
            say(bot, "箱子已经整理好了，无需调整");
            complete();
            return;
        }

        totalActions = moveQueue.size();
        say(bot, "计划执行 " + totalActions + " 次物品移动");
        say(bot, "开始整理...");
        phase = Phase.EXECUTE;
    }

    // ==================== 规划阶段 ====================

    private void planActions(AiBotEntity bot) {
        moveQueue.clear();

        // Phase 1: 合并同类物
        planMerge(bot);
        // Phase 2: 如果有≥3个箱子，分类整理
        if (chests.size() >= 3) {
            planSort(bot);
        }
    }

    // ---------- 合并同类物 ----------

    private void planMerge(AiBotEntity bot) {
        // 收集所有物品的总分布
        Map<Item, Map.Entry<ChestInfo, Integer>> bestChestForItem = new HashMap<>();

        for (ChestInfo ci : chests) {
            for (Map.Entry<Item, Integer> entry : ci.contents.entrySet()) {
                Item item = entry.getKey();
                int count = entry.getValue();
                Map.Entry<ChestInfo, Integer> best = bestChestForItem.get(item);
                if (best == null || count > best.getValue()) {
                    bestChestForItem.put(item, new AbstractMap.SimpleEntry<>(ci, count));
                }
            }
        }

        // 对每种物品，把其他箱子的合并到最佳箱子
        for (Map.Entry<Item, Map.Entry<ChestInfo, Integer>> entry : bestChestForItem.entrySet()) {
            Item item = entry.getKey();
            ChestInfo bestChest = entry.getValue().getKey();

            for (ChestInfo ci : chests) {
                if (ci == bestChest) continue;
                Integer count = ci.contents.get(item);
                if (count != null && count > 0) {
                    moveQueue.add(new MoveAction(ci.pos, bestChest.pos, item, count,
                        new ItemStack(item).getHoverName().getString(), true));
                }
            }
        }
    }

    // ---------- 分类整理 ----------

    private void planSort(AiBotEntity bot) {
        // 1. 计算每个箱子各类别物品数量
        Map<ChestInfo, Map<Category, Integer>> chestCategoryCounts = new HashMap<>();
        for (ChestInfo ci : chests) {
            Map<Category, Integer> catCounts = new HashMap<>();
            for (Item item : ci.contents.keySet()) {
                Category cat = categorizeItem(item);
                catCounts.merge(cat, ci.contents.get(item), Integer::sum);
            }
            chestCategoryCounts.put(ci, catCounts);
        }

        // 2. 为每个类别找到"最佳归属箱"（该类物品最多的箱子）
        Map<Category, ChestInfo> categoryChests = new HashMap<>();
        for (Category cat : Category.values()) {
            ChestInfo best = null;
            int bestCount = 0;
            for (ChestInfo ci : chests) {
                int count = chestCategoryCounts.get(ci).getOrDefault(cat, 0);
                if (count > bestCount) {
                    bestCount = count;
                    best = ci;
                }
            }
            categoryChests.put(cat, best);
        }

        // 3. 把每个箱子中不属于本箱主流类别的物品移动到对应的分类箱
        for (ChestInfo ci : chests) {
            // 找出本箱的主流类别
            Category dominant = null;
            int maxCount = 0;
            Map<Category, Integer> cc = chestCategoryCounts.get(ci);
            for (Category cat : Category.values()) {
                int count = cc.getOrDefault(cat, 0);
                if (count > maxCount) {
                    maxCount = count;
                    dominant = cat;
                }
            }
            if (dominant == null) continue;

            for (Map.Entry<Item, Integer> entry : ci.contents.entrySet()) {
                Item item = entry.getKey();
                Category itemCat = categorizeItem(item);
                ChestInfo targetChest = categoryChests.get(itemCat);

                // 如果物品类别与箱子主流类别不符，且有不同的目标箱子
                if (targetChest != null && targetChest != ci && itemCat != dominant) {
                    // 检查是否已经在合并队列中有这个物品的移动了
                    boolean alreadyPlanned = false;
                    for (MoveAction ma : moveQueue) {
                        if (ma.from.equals(ci.pos) && ma.item == item) {
                            alreadyPlanned = true;
                            break;
                        }
                    }
                    if (!alreadyPlanned) {
                        moveQueue.add(new MoveAction(ci.pos, targetChest.pos, item, entry.getValue(),
                            new ItemStack(item).getHoverName().getString(), false));
                    }
                }
            }
        }
    }

    // ==================== 执行阶段 ====================

    private void handleExecute(AiBotEntity bot) {
        if (moveQueue.isEmpty()) {
            phase = Phase.COMPLETED;
            say(bot, "箱子整理完成！");
            say(bot, "完成 " + completedActions + "/" + totalActions + " 次物品移动");
            complete();
            return;
        }

        String doneMsg = "完成 " + completedActions + "/" + totalActions + " 次移动";
        if (holdBuffer.isEmpty() && currentMove == null) {
            currentMove = moveQueue.poll();
            holdBuffer.clear();
            navStuckTicks = 0;
            if (currentMove != null) {
                setStatus(bot, doneMsg + " → 移动 " + currentMove.displayName + " x" + currentMove.count);
            }
        }

        if (currentMove == null) return;

        // 子状态机：从源箱子取出 → 导航到目标箱子 → 放入
        if (!holdBuffer.isEmpty()) {
            // 已持有物品，导航到目标箱子
            handlePutItems(bot);
        } else {
            // 还没取物品，导航到源箱子
            handleTakeItems(bot);
        }
    }

    // ---------- 取物品 ----------

    private void handleTakeItems(AiBotEntity bot) {
        if (currentMove == null) return;

        // 导航到源箱子
        if (!atTarget) {
            if (navigateToChest(bot, currentMove.from)) {
                atTarget = true;
            } else {
                return; // 还在导航中
            }
        }

        // 到达源箱子，取物品
        BlockEntity be = bot.level().getBlockEntity(currentMove.from);
        if (!(be instanceof Container chest)) {
            AiBotMod.LOGGER.warn("[ChestSorter] 源箱子无法访问: {}", currentMove.from);
            failMove(bot, "源箱子无法访问");
            return;
        }

        int remaining = currentMove.count;
        for (int i = 0; i < chest.getContainerSize() && remaining > 0; i++) {
            ItemStack stack = chest.getItem(i);
            if (!stack.isEmpty() && stack.is(currentMove.item)) {
                int take = Math.min(remaining, stack.getCount());
                stack.shrink(take);
                remaining -= take;
                holdBuffer.merge(currentMove.item, take, Integer::sum);
            }
        }
        chest.setChanged();

        if (remaining > 0 && remaining < currentMove.count) {
            AiBotMod.LOGGER.warn("[ChestSorter] 源箱子物品不足: 需要 {} 实际拿到 {}", currentMove.count, currentMove.count - remaining);
        }

        // 更新箱子缓存中剩余数量
        updateCache(currentMove.from, currentMove.item, currentMove.count);

        currentMove.count = currentMove.count - remaining; // 实际拿到的数量
        if (currentMove.count <= 0) {
            failMove(bot, "源箱子没有找到该物品");
            return;
        }

        // 标记离开，准备导航到目标箱子
        atTarget = false;
        navStuckTicks = 0;
        bot.getNavigation().stop();
        setStatus(bot, "取出 " + currentMove.displayName + " x" + currentMove.count + "，前往目标箱子...");
    }

    // ---------- 放物品 ----------

    private void handlePutItems(AiBotEntity bot) {
        if (currentMove == null) return;

        // 导航到目标箱子
        if (!atTarget) {
            if (navigateToChest(bot, currentMove.to)) {
                atTarget = true;
            } else {
                return;
            }
        }

        // 到达，放入物品
        BlockEntity be = bot.level().getBlockEntity(currentMove.to);
        if (!(be instanceof Container chest)) {
            AiBotMod.LOGGER.warn("[ChestSorter] 目标箱子无法访问: {}", currentMove.to);
            // 物品还在 holdBuffer 里，放弃
            holdBuffer.clear();
            failMove(bot, "目标箱子无法访问");
            return;
        }

        for (Map.Entry<Item, Integer> entry : holdBuffer.entrySet()) {
            Item item = entry.getKey();
            int remaining = entry.getValue();
            for (int i = 0; i < chest.getContainerSize() && remaining > 0; i++) {
                ItemStack slot = chest.getItem(i);
                if (slot.isEmpty()) {
                    int put = Math.min(remaining, 64);
                    chest.setItem(i, new ItemStack(item, put));
                    remaining -= put;
                } else if (slot.is(item) && slot.getCount() < slot.getMaxStackSize()) {
                    int space = slot.getMaxStackSize() - slot.getCount();
                    int put = Math.min(space, remaining);
                    slot.grow(put);
                    remaining -= put;
                }
            }
            // 如果还有剩余，放回源箱子或丢弃
            if (remaining > 0) {
                AiBotMod.LOGGER.warn("[ChestSorter] 目标箱子满了，剩余 {} x{}",
                    new ItemStack(item).getHoverName().getString(), remaining);
            }
        }
        chest.setChanged();
        holdBuffer.clear();

        // 完成一次移动
        completedActions++;
        String doneMsg = "已完成 " + completedActions + "/" + totalActions + " 次移动";
        say(bot, doneMsg + ": " + currentMove.displayName + (currentMove.isMerge ? " (合并)" : " (分类)"));

        currentMove = null;
        atTarget = false;
        navStuckTicks = 0;
        ConversationLogger.logBotCommand("ChestSorter 移动: " + doneMsg);
    }

    // ---------- 辅助方法 ----------

    private boolean navigateToChest(AiBotEntity bot, BlockPos chestPos) {
        BlockPos standPos = findStandPos(bot, chestPos);
        if (standPos == null) return false;

        double dist = bot.distanceToSqr(standPos.getX() + 0.5, standPos.getY(), standPos.getZ() + 0.5);
        if (dist < 2.5) {
            bot.getNavigation().stop();
            navStuckTicks = 0;
            return true;
        }

        navStuckTicks++;
        if (navStuckTicks == 1 || navStuckTicks % 20 == 0) {
            boolean started = bot.getNavigation().moveTo(standPos.getX() + 0.5, standPos.getY(), standPos.getZ() + 0.5, 1.0D);
            if (!started && navStuckTicks > 200) {  // 10秒超时，跳过此箱子
                AiBotMod.LOGGER.warn("[ChestSorter] 导航到箱子 {} 超时，跳过", chestPos);
                navStuckTicks = 0;
                bot.getNavigation().stop();
                return true;
            }
        }
        return false;
    }

    private BlockPos findStandPos(AiBotEntity bot, BlockPos chestPos) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                BlockPos candidate = new BlockPos(chestPos.getX() + dx, chestPos.getY(), chestPos.getZ() + dz);
                if (bot.level().getBlockState(candidate).isAir() &&
                    bot.level().getBlockState(candidate.below()).isSolid()) {
                    return candidate;
                }
            }
        }
        // 退回到箱子正下方
        return new BlockPos(chestPos.getX(), chestPos.getY() - 1, chestPos.getZ());
    }

    /** 更新缓存的箱子内容（用于后续规划参考） */
    private void updateCache(BlockPos chestPos, Item item, int removedCount) {
        for (ChestInfo ci : chests) {
            if (ci.pos.equals(chestPos)) {
                int curr = ci.contents.getOrDefault(item, 0);
                int newCount = Math.max(0, curr - removedCount);
                if (newCount == 0) ci.contents.remove(item);
                else ci.contents.put(item, newCount);
                return;
            }
        }
    }

    private void failMove(AiBotEntity bot, String reason) {
        holdBuffer.clear();
        completedActions++;
        if (currentMove != null) {
            say(bot, "⚠️ 移动 " + currentMove.displayName + " 失败: " + reason);
        }
        currentMove = null;
        atTarget = false;
        navStuckTicks = 0;
    }

    // ==================== 完成/撤销 ====================

    @Override
    protected void complete() {
        state = State.COMPLETED;
    }

    @Override
    protected void fail(String reason) {
        state = State.FAILED;
        failReason = reason;
    }
}
