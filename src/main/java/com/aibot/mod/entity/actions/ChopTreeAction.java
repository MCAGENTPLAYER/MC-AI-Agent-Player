package com.aibot.mod.entity.actions;

import com.aibot.mod.entity.AiBotEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.*;

/**
 * 砍树算法：
 * 1. BFS 扫描全树 → 按 Y 从低到高排序
 * 2. 导航到树旁边（非正下方）的可用站立位
 * 3. 从下往上逐个破坏原木（可隔树叶破坏）
 * 4. 破坏后清除相邻树叶
 * 5. 捡掉落 → 补种 → 下一棵
 */
public class ChopTreeAction implements BotAction {
    private final AiBotEntity bot;
    private int maxChopCount = 27;
    private int chopCount = 0;
    private int mineProgress = 0;
    private BlockPos targetBlockPos = null;
    private int navStuckTicks = 0;
    private double lastNavDist = 0;
    private final Set<BlockPos> excludedLogs = new HashSet<>();
    private boolean needsPickupAfterChop = false;
    private boolean completed = false;
    private boolean failed = false;
    private String failReason = "";

    // ===== 逐个砍状态 =====
    private List<BlockPos> treeLogs = null;       // 当前树的原木列表（BFS 扫描）
    private int currentLogIndex = 0;              // 当前要砍的原木索引
    private BlockPos standingPos = null;          // Bot 应该站的位置
    private boolean navigatingToTree = false;     // 正在导航到树的站立位

    // ===== 补种 =====
    private BlockPos replantPos = null;
    private boolean needsReplant = false;
    private int replantStuckTicks = 0;
    private Item replantSaplingType = null;
    private BlockPos pendingTreeBase = null;
    private Item pendingSaplingType = null;

    public ChopTreeAction(AiBotEntity bot) {
        this.bot = bot;
    }

    public ChopTreeAction(AiBotEntity bot, int maxCount) {
        this.bot = bot;
        this.maxChopCount = maxCount;
    }

    @Override
    public boolean start(AiBotEntity bot) {
        completed = false;
        failed = false;
        failReason = "";
        chopCount = 0;
        mineProgress = 0;
        targetBlockPos = null;
        navStuckTicks = 0;
        lastNavDist = 0;
        excludedLogs.clear();
        needsPickupAfterChop = false;
        treeLogs = null;
        currentLogIndex = 0;
        standingPos = null;
        navigatingToTree = false;
        replantPos = null;
        needsReplant = false;
        replantStuckTicks = 0;
        replantSaplingType = null;
        pendingTreeBase = null;
        pendingSaplingType = null;
        return true;
    }

    @Override
    public boolean tick(AiBotEntity bot) {
        if (completed || failed) return true;

        // ===== 补种阶段 =====
        if (needsReplant && replantPos != null) {
            return handleReplant();
        }

        // ===== 完成 / 背包满检查 =====
        if (chopCount >= maxChopCount) {
            bot.setStatus("Finished! " + chopCount + "/" + maxChopCount + " logs");
            completed = true;
            return true;
        }
        if (bot.isInventoryFull()) {
            bot.setStatus("Inventory full! " + chopCount + "/" + maxChopCount);
            failed = true;
            failReason = "Inventory full";
            return true;
        }

        // ===== 捡掉落阶段 =====
        if (needsPickupAfterChop) {
            return handlePickupDrops();
        }

        // ===== 大树砍完，换下一棵 =====
        if (treeLogs != null && currentLogIndex >= treeLogs.size()) {
            // 捡掉落
            List<ItemEntity> drops = bot.level().getEntitiesOfClass(ItemEntity.class,
                new AABB(bot.blockPosition()).inflate(8.0D));
            drops.removeIf(e -> !e.isAlive() || e.getItem().isEmpty());
            if (!drops.isEmpty()) {
                needsPickupAfterChop = true;
                return false;
            }
            // 触发补种
            if (pendingTreeBase != null && pendingSaplingType != null && hasSapling(pendingSaplingType)) {
                replantPos = pendingTreeBase;
                replantSaplingType = pendingSaplingType;
                needsReplant = true;
                pendingTreeBase = null;
                pendingSaplingType = null;
                return false;
            }
            pendingTreeBase = null;
            pendingSaplingType = null;
            treeLogs = null;
            standingPos = null;
            navigatingToTree = false;
            targetBlockPos = null;
            // fall through to find next tree
        }

        // ===== 没有当前树 → BFS 扫描找一棵 =====
        if (treeLogs == null) {
            BlockPos treeBase = findNearestTreeBase();
            if (treeBase == null) {
                bot.setStatus("No tree found");
                failed = true;
                failReason = "No tree found";
                return true;
            }
            // BFS 扫描整棵树
            treeLogs = scanEntireTree(treeBase);
            if (treeLogs.isEmpty()) {
                excludedLogs.add(treeBase);
                treeLogs = null;
                return false;
            }
            // 按 Y 从低到高排序
            treeLogs.sort(Comparator.comparingInt(BlockPos::getY));
            currentLogIndex = 0;

            // 记录补种信息（取最下面一格原木）
            BlockPos lowest = treeLogs.get(0);
            pendingTreeBase = lowest;
            pendingSaplingType = getSaplingForLog(bot.level().getBlockState(lowest));

            // 找站立位（树旁边）
            standingPos = findStandingPosition(treeBase);
            if (standingPos == null) {
                // 找不到站立位，用树底位置（原逻辑兼容）
                standingPos = treeBase;
            }
            navigatingToTree = true;
            targetBlockPos = treeLogs.get(0);
            bot.setStatus("Found tree, " + treeLogs.size() + " logs");
        }

        // ===== 导航到树的站立位 =====
        if (navigatingToTree) {
            return handleNavigateToTree();
        }

        // ===== 逐个破坏原木 =====
        return handleDestroyLog();
    }

    // ==================== 导航到树旁边 ====================

    /**
     * 在树周围找一个可站立的位置（树旁边 1~2 格，不在正下方）
     * 树叶视为可通过
     */
    private BlockPos findStandingPosition(BlockPos treeBase) {
        Direction[] dirs = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST};

        // 优先找正方向 offset=1~2
        for (Direction dir : dirs) {
            for (int offset = 1; offset <= 2; offset++) {
                BlockPos candidate = treeBase.relative(dir, offset);

                if (isStandable(candidate)) return candidate;
            }
        }

        // 其次找对角线 offset=1
        for (int dx = -1; dx <= 1; dx += 2) {
            for (int dz = -1; dz <= 1; dz += 2) {
                BlockPos candidate = treeBase.offset(dx, 0, dz);
                if (isStandable(candidate)) return candidate;
            }
        }

        return null;
    }

    /** 检查某个位置 Bot 能否站立（树叶/空气都算可通过） */
    private boolean isStandable(BlockPos pos) {
        // 脚下必须是实心方块
        if (bot.level().getBlockState(pos.below()).isAir()) return false;

        // 身体位置：空气 或 树叶
        BlockState bodyState = bot.level().getBlockState(pos);
        if (!bodyState.isAir() && !isLeafBlock(bodyState)) return false;

        // 头部位置：空气 或 树叶
        BlockState headState = bot.level().getBlockState(pos.above());
        if (!headState.isAir() && !isLeafBlock(headState)) return false;

        return true;
    }

    /** 导航到树的站立位 */
    private boolean handleNavigateToTree() {
        if (standingPos == null) {
            navigatingToTree = false;
            return false;
        }

        double dist = bot.distanceToSqr(
            standingPos.getX() + 0.5,
            standingPos.getY() + 0.5,
            standingPos.getZ() + 0.5);

        if (dist <= 2.5) {
            // 到达
            navigatingToTree = false;
            bot.getNavigation().stop();
            return false;
        }

        if (dist > 4096) { // 64^2 太远
            resetCurrentTree();
            return false;
        }

        boolean started = bot.getNavigation().moveTo(
            standingPos.getX() + 0.5, standingPos.getY(), standingPos.getZ() + 0.5, 1.0D);
        if (!started) {
            navStuckTicks++;
            if (navStuckTicks > 20) {
                resetCurrentTree();
                navStuckTicks = 0;
            }
            return false;
        }

        // 卡住检测
        double sqrDist = bot.distanceToSqr(
            standingPos.getX() + 0.5, standingPos.getY(), standingPos.getZ() + 0.5);
        if (sqrDist < lastNavDist - 0.1) {
            navStuckTicks = 0;
        } else {
            navStuckTicks++;
            if (navStuckTicks > 100) {
                resetCurrentTree();
                navStuckTicks = 0;
            }
        }
        lastNavDist = sqrDist;
        bot.setStatus("Moving to tree... " + chopCount + "/" + maxChopCount);
        return false;
    }

    /**
     * 寻路到当前要砍的原木旁边（高处的原木需走到树旁地面上砍，够不着则放弃）
     */
    private boolean navigateToLog(BlockPos logPos) {
        BlockPos navTarget = new BlockPos(logPos.getX(), standingPos.getY(), logPos.getZ());
        double dist = bot.distanceToSqr(
            navTarget.getX() + 0.5, navTarget.getY() + 0.5, navTarget.getZ() + 0.5);

        if (dist <= 2.5) {
            bot.getNavigation().stop();
            return true;
        }

        if (dist > 64) return true; // 强制认为到达

        boolean started = bot.getNavigation().moveTo(
            navTarget.getX() + 0.5, navTarget.getY(), navTarget.getZ() + 0.5, 1.0D);
        if (!started) return true;

        return false;
    }

    // ==================== 逐个破坏原木 ====================

    /**
     * BFS 扫描整棵树，返回所有相连原木的列表
     */
    private List<BlockPos> scanEntireTree(BlockPos start) {
        Set<BlockPos> visited = new HashSet<>();
        Queue<BlockPos> queue = new LinkedList<>();
        List<BlockPos> logs = new ArrayList<>();
        queue.add(start);
        visited.add(start);

        while (!queue.isEmpty()) {
            BlockPos pos = queue.poll();
            if (isLogBlock(bot.level().getBlockState(pos))) {
                logs.add(pos);
            }
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) continue;
                        BlockPos neighbor = pos.offset(dx, dy, dz);
                        if (!visited.contains(neighbor) && isLogBlock(bot.level().getBlockState(neighbor))) {
                            visited.add(neighbor);
                            queue.add(neighbor);
                        }
                    }
                }
            }
        }
        return logs;
    }

    /** 逐个破坏当前树的下一个原木 */
    private boolean handleDestroyLog() {
        if (treeLogs == null || currentLogIndex >= treeLogs.size()) {
            return false;
        }

        BlockPos logPos = treeLogs.get(currentLogIndex);

        // 原木还在吗？
        if (!isLogBlock(bot.level().getBlockState(logPos))) {
            currentLogIndex++;
            return false;
        }

        // 清除 Bot 到原木路径上的树叶（隔树叶砍，但要保证路径不堵死）
        clearPathLeaves(logPos);

        if (!canReachBlock(logPos)) {
            // 够不着 → 走到原木下方尝试
            if (navigateToLog(logPos)) {
                // 还是够不着 → 放弃这棵树剩下的原木
                excludedLogs.addAll(treeLogs);
                resetCurrentTree();
                bot.setStatus("Can't reach log, skip tree");
            }
            return false;
        }

        // 距离够 → 破坏
        equipBestAxe();
        bot.getLookControl().setLookAt(
            logPos.getX() + 0.5, logPos.getY() + 0.5, logPos.getZ() + 0.5);
        bot.swing(InteractionHand.MAIN_HAND);
        mineProgress++;

        if (mineProgress >= 20) {
            equipBestAxe();

            // 破坏单个原木
            bot.level().destroyBlock(logPos, true, bot);
            chopCount++;

            // 破坏后清除相邻树叶（让光照进来）
            clearAdjacentLeaves(logPos);

            // 消耗斧头耐久
            ItemStack axe = bot.getMainHandItem();
            if (!axe.isEmpty()) {
                axe.hurtAndBreak(1, bot, (e) -> {});
            }

            bot.setStatus("Chopped! " + chopCount + "/" + maxChopCount);
            mineProgress = 0;
            currentLogIndex++;

            if (chopCount >= maxChopCount) {
                bot.setStatus("Finished! " + chopCount + "/" + maxChopCount + " logs");
                completed = true;
                return true;
            }
            if (bot.isInventoryFull()) {
                bot.setStatus("Inventory full! " + chopCount + "/" + maxChopCount);
                failed = true;
                failReason = "Inventory full";
                return true;
            }
        } else {
            float progress = (float) mineProgress / 20.0F;
            bot.setStatus("Chopping... " + (int)(progress * 100) + "% " + chopCount + "/" + maxChopCount);
        }

        return false;
    }

    /** 清除 Bot 到目标原木路径上的树叶 */
    private void clearPathLeaves(BlockPos targetLog) {
        BlockPos botPos = bot.blockPosition();

        // 从 Bot 到目标原木的射线上的方块
        List<BlockPos> lineBlocks = getBlocksOnLine(botPos, targetLog);
        for (BlockPos pos : lineBlocks) {
            if (isLeafBlock(bot.level().getBlockState(pos))) {
                bot.level().destroyBlock(pos, true, bot);
            }
        }
    }

    /** 清除原木周围的树叶（紧邻的 3×3×3） */
    private void clearAdjacentLeaves(BlockPos logPos) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dy == 0 && dz == 0) continue;
                    BlockPos pos = logPos.offset(dx, dy, dz);
                    if (isLeafBlock(bot.level().getBlockState(pos))) {
                        bot.level().destroyBlock(pos, false, bot); // 不产生掉落物
                    }
                }
            }
        }
    }

    /** 获取两点之间的方块列表（Bresenham 直线） */
    private List<BlockPos> getBlocksOnLine(BlockPos from, BlockPos to) {
        List<BlockPos> blocks = new ArrayList<>();
        int dx = to.getX() - from.getX();
        int dy = to.getY() - from.getY();
        int dz = to.getZ() - from.getZ();
        int steps = Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
        if (steps == 0) return blocks;

        for (int i = 1; i < steps; i++) {
            int x = from.getX() + (dx * i) / steps;
            int y = from.getY() + (dy * i) / steps;
            int z = from.getZ() + (dz * i) / steps;
            blocks.add(new BlockPos(x, y, z));
        }
        return blocks;
    }

    // ==================== 捡掉落 ====================

    /** 处理捡掉落物 */
    private boolean handlePickupDrops() {
        List<ItemEntity> drops = bot.level().getEntitiesOfClass(ItemEntity.class,
            new AABB(bot.blockPosition()).inflate(8.0D));
        drops.removeIf(e -> !e.isAlive() || e.getItem().isEmpty());

        if (!drops.isEmpty()) {
            ItemEntity nearest = drops.get(0);
            double minDist = bot.distanceToSqr(nearest.position());
            for (ItemEntity item : drops) {
                double dist = bot.distanceToSqr(item.position());
                if (dist < minDist) {
                    minDist = dist;
                    nearest = item;
                }
            }
            bot.getNavigation().moveTo(nearest, 1.0D);
            bot.setStatus("Picking up drops... " + chopCount + "/" + maxChopCount);
            return false;
        }

        needsPickupAfterChop = false;

        // 捡完掉落 → 触发补种
        if (pendingTreeBase != null && pendingSaplingType != null && hasSapling(pendingSaplingType)) {
            replantPos = pendingTreeBase;
            replantSaplingType = pendingSaplingType;
            needsReplant = true;
            pendingTreeBase = null;
            pendingSaplingType = null;
        }

        return false;
    }

    // ==================== 工具方法 ====================

    private boolean canReachBlock(BlockPos pos) {
        double horizontalDist = Math.sqrt(
            Math.pow(pos.getX() + 0.5 - bot.getX(), 2) +
            Math.pow(pos.getZ() + 0.5 - bot.getZ(), 2));
        double verticalDist = Math.abs(pos.getY() + 0.5 - (bot.getY() + bot.getBbHeight() / 2));
        return horizontalDist <= 5.0D && verticalDist <= 7.0D;
    }

    private BlockPos findNearestLog() {
        BlockPos playerPos = bot.blockPosition();
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;
        int[] ranges = {8, 16, 32};

        for (int range : ranges) {
            for (int dx = -range; dx <= range; dx++) {
                for (int dy = -10; dy <= 20; dy++) {
                    for (int dz = -range; dz <= range; dz++) {
                        BlockPos pos = playerPos.offset(dx, dy, dz);
                        if (excludedLogs.contains(pos)) continue;
                        BlockState state = bot.level().getBlockState(pos);
                        if (isLogBlock(state)) {
                            double dist = pos.distSqr(playerPos);
                            if (dist < minDist) {
                                minDist = dist;
                                nearest = pos;
                            }
                        }
                    }
                }
            }
            if (nearest != null) break;
        }
        return nearest;
    }

    private BlockPos findNearestTreeBase() {
        BlockPos nearestLog = findNearestLog();
        if (nearestLog == null) return null;

        Queue<BlockPos> queue = new LinkedList<>();
        Set<BlockPos> visited = new HashSet<>();
        queue.add(nearestLog);
        visited.add(nearestLog);

        while (!queue.isEmpty()) {
            BlockPos pos = queue.poll();

            if (!bot.level().getBlockState(pos.below()).isAir()) {
                return pos;
            }

            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) continue;
                        BlockPos neighbor = pos.offset(dx, dy, dz);
                        if (!visited.contains(neighbor) && isLogBlock(bot.level().getBlockState(neighbor))) {
                            visited.add(neighbor);
                            queue.add(neighbor);
                        }
                    }
                }
            }
        }
        return nearestLog;
    }

    private void resetCurrentTree() {
        treeLogs = null;
        currentLogIndex = 0;
        standingPos = null;
        navigatingToTree = false;
        targetBlockPos = null;
    }

    private boolean isLeafBlock(BlockState state) {
        return state.is(BlockTags.LEAVES);
    }

    private boolean isLogBlock(BlockState state) {
        return state.is(BlockTags.LOGS);
    }

    private void equipBestAxe() {
        ItemStack current = bot.getItemInHand(InteractionHand.MAIN_HAND);
        if (!current.isEmpty() && (current.is(Items.WOODEN_AXE) || current.is(Items.STONE_AXE) ||
            current.is(Items.IRON_AXE) || current.is(Items.GOLDEN_AXE) ||
            current.is(Items.DIAMOND_AXE) || current.is(Items.NETHERITE_AXE))) {
            return;
        }

        ItemStack bestAxe = bot.findAndRemoveTool(
                Items.NETHERITE_AXE, Items.DIAMOND_AXE, Items.GOLDEN_AXE,
                Items.IRON_AXE, Items.STONE_AXE, Items.WOODEN_AXE);

        if (!bestAxe.isEmpty()) {
            bot.setItemInHand(InteractionHand.MAIN_HAND, bestAxe);
        }
    }

    // ========== 补种 ==========

    /** 检查背包是否有指定树苗 */
    private boolean hasSapling(Item saplingType) {
        if (saplingType == null) return false;
        SimpleContainer inv = bot.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && stack.is(saplingType)) return true;
        }
        return false;
    }

    /** 从背包取出树苗 ItemStack */
    private ItemStack findSaplingStack(Item saplingType) {
        if (saplingType == null) return ItemStack.EMPTY;
        SimpleContainer inv = bot.getInventory();
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!stack.isEmpty() && stack.is(saplingType)) return stack;
        }
        return ItemStack.EMPTY;
    }

    /** 原木类型 → 对应树苗 */
    private Item getSaplingForLog(BlockState logState) {
        if (logState.is(Blocks.OAK_LOG)) return Items.OAK_SAPLING;
        if (logState.is(Blocks.BIRCH_LOG)) return Items.BIRCH_SAPLING;
        if (logState.is(Blocks.SPRUCE_LOG)) return Items.SPRUCE_SAPLING;
        if (logState.is(Blocks.JUNGLE_LOG)) return Items.JUNGLE_SAPLING;
        if (logState.is(Blocks.ACACIA_LOG)) return Items.ACACIA_SAPLING;
        if (logState.is(Blocks.DARK_OAK_LOG)) return Items.DARK_OAK_SAPLING;
        if (logState.is(Blocks.CHERRY_LOG)) return Items.CHERRY_SAPLING;
        if (logState.is(Blocks.MANGROVE_LOG)) return Items.MANGROVE_PROPAGULE;

        ResourceLocation key = ForgeRegistries.BLOCKS.getKey(logState.getBlock());
        if (key != null && key.getPath().endsWith("_log")) {
            String saplingPath = key.getPath().substring(0, key.getPath().length() - 4) + "_sapling";
            ResourceLocation saplingKey = new ResourceLocation(key.getNamespace(), saplingPath);
            Item item = ForgeRegistries.ITEMS.getValue(saplingKey);
            if (item != null && item != Items.AIR) return item;
        }
        return null;
    }

    /** 补种处理 */
    private boolean handleReplant() {
        if (replantPos == null) {
            needsReplant = false;
            return false;
        }

        double dist = bot.distanceToSqr(replantPos.getX() + 0.5, replantPos.getY() + 0.5, replantPos.getZ() + 0.5);

        if (dist > 2.5) {
            boolean started = bot.getNavigation().moveTo(
                replantPos.getX() + 0.5, replantPos.getY(), replantPos.getZ() + 0.5, 1.0D);
            if (!started) {
                replantStuckTicks++;
                if (replantStuckTicks > 40) {
                    needsReplant = false;
                    replantPos = null;
                    replantSaplingType = null;
                    replantStuckTicks = 0;
                }
                return false;
            }
            if (dist < 4.0) {
                bot.getNavigation().stop();
            }
            bot.setStatus("去补种...");
            return false;
        }

        bot.getNavigation().stop();
        ItemStack saplingStack = findSaplingStack(replantSaplingType);
        if (!saplingStack.isEmpty() && saplingStack.getItem() instanceof BlockItem blockItem) {
            if (bot.level().getBlockState(replantPos).isAir()) {
                bot.level().setBlock(replantPos, blockItem.getBlock().defaultBlockState(), 3);
                saplingStack.shrink(1);
                bot.setStatus("补种完成");
            }
        }

        needsReplant = false;
        replantPos = null;
        replantSaplingType = null;
        replantStuckTicks = 0;
        return false;
    }

    @Override
    public String getName() {
        return "Chop Tree";
    }

    @Override
    public boolean isCompleted() {
        return completed;
    }

    @Override
    public boolean isFailed() {
        return failed;
    }

    @Override
    public String getFailReason() {
        return failReason;
    }

    @Override
    public void stop(AiBotEntity bot) {
        completed = true;
        bot.getNavigation().stop();
    }

    public int getChopCount() {
        return chopCount;
    }

    public int getMaxChopCount() {
        return maxChopCount;
    }
}
