package com.aibot.mod.entity.actions;

import com.aibot.mod.EnvironmentScanner;
import com.aibot.mod.entity.AiBotEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Queue;
import java.util.Set;

/**
 * 矿洞露头矿采掘：不挖矿道，只在自然矿洞/开阔地底寻找"视线可见"的露头矿石挖取。
 *
 * 状态机：SCAN（分片扫描视野内露头矿石）→ TRAVEL（导航靠近）→ MINE（挖矿脉）→ EXPLORE（没矿时走几步再扫）
 *
 * 与 MineTunnelAction（挖矿道）的区别：
 * - 不记录矿道位置，不依赖连续路径，天然适合 AI 的"找坐标 → 走过去 → 挖"思维
 * - 扫描用视线遮挡判定（EnvironmentScanner.hasLineOfSight），只挖露出来的矿石，不透视穿墙
 * - 全部逻辑分片执行在 server tick 内（无 sleep、无转头），不会卡服
 */
public class MineOreAction implements BotAction {
    private final AiBotEntity bot;
    private final int maxCount;
    private int mined = 0;
    private int totalTicks = 0;

    private enum Phase { SCAN, TRAVEL, MINE, EXPLORE }
    private Phase phase = Phase.SCAN;

    // 扫描参数
    private static final int SCAN_RADIUS = 20;
    private static final int SCAN_SLICE = 300;      // 每 tick 检查的方块数（分片防卡 tick）
    private List<BlockPos> candidates = new ArrayList<>();
    private int scanIndex = 0;

    // 目标
    private BlockPos targetOre = null;
    private int mineProgress = 0;

    // 探索（没找到矿时随机走几步再扫）
    private BlockPos exploreTarget = null;
    private int exploreStuckTicks = 0;
    private double lastExploreDist = 0;
    private int exploreAttempts = 0;
    private static final int MAX_EXPLORE_ATTEMPTS = 3;

    // 导航
    private int navStuckTicks = 0;
    private double lastNavDist = 0;

    private boolean completed = false;
    private boolean failed = false;
    private String failReason = "";

    public MineOreAction(AiBotEntity bot, int count) {
        this.bot = bot;
        this.maxCount = Math.max(1, count);
    }

    @Override
    public boolean start(AiBotEntity bot) {
        completed = false;
        failed = false;
        failReason = "";
        mined = 0;
        totalTicks = 0;
        phase = Phase.SCAN;
        candidates.clear();
        scanIndex = 0;
        targetOre = null;
        mineProgress = 0;
        exploreTarget = null;
        exploreAttempts = 0;
        navStuckTicks = 0;
        lastNavDist = 0;
        return true;
    }

    @Override
    public boolean tick(AiBotEntity bot) {
        if (completed || failed) return true;
        totalTicks++;

        if (mined >= maxCount) {
            bot.setStatus("挖矿完成 " + mined + "/" + maxCount);
            completed = true;
            return true;
        }
        if (bot.isInventoryFull()) {
            bot.setStatus("背包满了，挖矿结束");
            failed = true;
            failReason = "背包满了";
            return true;
        }
        if (totalTicks > 6000) {
            bot.setStatus("挖矿超时");
            failed = true;
            failReason = "挖矿超时（5分钟）";
            return true;
        }

        switch (phase) {
            case SCAN -> doScan();
            case TRAVEL -> doTravel();
            case MINE -> doMine();
            case EXPLORE -> doExplore();
        }
        return completed || failed;
    }

    // ===== SCAN：分片扫描视野内露头矿石（由近及远） =====
    private void doScan() {
        if (candidates.isEmpty()) {
            buildCandidates();
        }

        int checked = 0;
        while (scanIndex < candidates.size() && checked < SCAN_SLICE) {
            BlockPos pos = candidates.get(scanIndex++);
            checked++;
            BlockState st = bot.level().getBlockState(pos);
            if (st.isAir()) continue;
            if (!isOreBlock(st)) continue;
            // 视线可见才算"露出来的矿石"
            if (!EnvironmentScanner.hasLineOfSight(
                    bot.level(), bot.blockPosition(), pos.getX(), pos.getY(), pos.getZ())) continue;
            targetOre = pos;
            candidates.clear();
            scanIndex = 0;
            phase = Phase.TRAVEL;
            bot.setStatus("看到露头矿石，坐标 " + pos.getX() + "," + pos.getY() + "," + pos.getZ());
            return;
        }

        if (scanIndex >= candidates.size()) {
            candidates.clear();
            scanIndex = 0;
            if (exploreAttempts >= MAX_EXPLORE_ATTEMPTS) {
                failed = true;
                failReason = "周围没找到露头矿石";
                bot.setStatus("周围没找到露头矿石，可能该换个矿洞了");
                return;
            }
            phase = Phase.EXPLORE;
            exploreTarget = null;
            bot.setStatus("视野内没有矿石，走几步再看看...");
        }
    }

    private void buildCandidates() {
        BlockPos center = bot.blockPosition();
        int cy = center.getY();
        int r = SCAN_RADIUS;
        List<BlockPos> list = new ArrayList<>();
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (dx * dx + dz * dz > r * r) continue;   // 圆形视野
                for (int dy = -6; dy <= 10; dy++) {
                    list.add(center.offset(dx, dy, dz));
                }
            }
        }
        // 由近及远：先水平距离近的，再垂直偏移小的
        list.sort(Comparator
                .comparingInt((BlockPos p) -> p.distManhattan(center))
                .thenComparingInt(p -> Math.abs(p.getY() - cy)));
        candidates = list;
    }

    // ===== TRAVEL：导航靠近目标矿石 =====
    private void doTravel() {
        if (targetOre == null) {
            phase = Phase.SCAN;
            return;
        }
        double dist = bot.distanceToSqr(
                targetOre.getX() + 0.5, targetOre.getY() + 0.5, targetOre.getZ() + 0.5);
        if (dist <= 4.5 * 4.5) {
            navStuckTicks = 0;
            phase = Phase.MINE;
            return;
        }

        boolean started = bot.getNavigation().moveTo(
                targetOre.getX() + 0.5, targetOre.getY(), targetOre.getZ() + 0.5, 1.0D);
        if (!started) {
            navStuckTicks++;
            if (navStuckTicks > 40) {
                navStuckTicks = 0;
                giveUpTarget("过不去，换一个矿石");
            }
            return;
        }

        if (dist < lastNavDist - 0.1) {
            navStuckTicks = 0;
        } else {
            navStuckTicks++;
            if (navStuckTicks > 120) {
                navStuckTicks = 0;
                giveUpTarget("卡住了，换一个矿石");
                return;
            }
        }
        lastNavDist = dist;
    }

    private void giveUpTarget(String status) {
        bot.setStatus(status);
        targetOre = null;
        navStuckTicks = 0;
        lastNavDist = 0;
        phase = Phase.SCAN;
    }

    // ===== MINE：靠近后挖矿脉 =====
    private void doMine() {
        if (targetOre == null) {
            phase = Phase.SCAN;
            return;
        }
        BlockState state = bot.level().getBlockState(targetOre);
        if (!isOreBlock(state)) {
            giveUpTarget("矿石已经没了");
            return;
        }
        double dist = bot.distanceToSqr(
                targetOre.getX() + 0.5, targetOre.getY() + 0.5, targetOre.getZ() + 0.5);
        if (dist > 4.5 * 4.5) {
            phase = Phase.TRAVEL;
            return;
        }
        if (!canReachBlock(targetOre)) {
            giveUpTarget("够不到这个矿石");
            return;
        }

        navStuckTicks = 0;
        bot.getNavigation().stop();
        bot.getLookControl().setLookAt(
                targetOre.getX() + 0.5, targetOre.getY() + 0.5, targetOre.getZ() + 0.5);
        equipBestPickaxe();
        bot.swing(InteractionHand.MAIN_HAND);
        mineProgress++;

        if (mineProgress >= 10) {
            mineProgress = 0;
            int n = destroyOreVein(targetOre);
            mined += n;
            targetOre = null;
            if (mined >= maxCount) {
                bot.setStatus("挖矿完成 " + mined + "/" + maxCount);
                completed = true;
                return;
            }
            // 挖完稍停，让掉落物拾取延迟结束后被自动捡起
            phase = Phase.SCAN;
            bot.setStatus("挖到 " + n + " 块矿石，共 " + mined + "/" + maxCount + "，继续找...");
        }
    }

    private int destroyOreVein(BlockPos start) {
        BlockState startState = bot.level().getBlockState(start);
        if (!isOreBlock(startState)) return 0;

        Queue<BlockPos> queue = new LinkedList<>();
        Set<BlockPos> visited = new HashSet<>();
        var targetBlock = startState.getBlock();
        queue.add(start);
        visited.add(start);
        int count = 0;

        while (!queue.isEmpty()) {
            BlockPos pos = queue.poll();
            BlockState state = bot.level().getBlockState(pos);
            if (state.is(targetBlock) && isOreBlock(state)) {
                bot.level().destroyBlock(pos, true, bot);
                count++;
            }
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        if (dx == 0 && dy == 0 && dz == 0) continue;
                        BlockPos neighbor = pos.offset(dx, dy, dz);
                        if (!visited.contains(neighbor) && bot.level().getBlockState(neighbor).is(targetBlock)) {
                            queue.add(neighbor);
                            visited.add(neighbor);
                        }
                    }
                }
            }
        }
        return count;
    }

    // ===== EXPLORE：没找到矿时随机走几步换个视野 =====
    private void doExplore() {
        if (exploreTarget == null) {
            // 选一个随机方向走 6~14 格（尽量保持当前 Y，可落脚）
            double angle = bot.getRandom().nextDouble() * Math.PI * 2.0;
            int len = 6 + bot.getRandom().nextInt(9);
            exploreTarget = new BlockPos(
                    bot.getBlockX() + (int) Math.round(Math.cos(angle) * len),
                    bot.getBlockY(),
                    bot.getBlockZ() + (int) Math.round(Math.sin(angle) * len));
            lastExploreDist = 0;
            exploreStuckTicks = 0;
        }

        double dist = bot.distanceToSqr(
                exploreTarget.getX() + 0.5, exploreTarget.getY() + 0.5, exploreTarget.getZ() + 0.5);
        if (dist <= 1.5 * 1.5) {
            exploreAttempts++;
            exploreTarget = null;
            phase = Phase.SCAN;
            bot.setStatus("到了新位置，重新找矿石...");
            return;
        }

        boolean started = bot.getNavigation().moveTo(
                exploreTarget.getX() + 0.5, exploreTarget.getY(), exploreTarget.getZ() + 0.5, 1.0D);
        if (!started) {
            exploreStuckTicks++;
            if (exploreStuckTicks > 30) {
                exploreAttempts++;
                exploreTarget = null;
                phase = Phase.SCAN;
            }
            return;
        }

        if (dist < lastExploreDist - 0.1) {
            exploreStuckTicks = 0;
        } else {
            exploreStuckTicks++;
            if (exploreStuckTicks > 160) {
                exploreAttempts++;
                exploreTarget = null;
                phase = Phase.SCAN;
                bot.setStatus("走不动，换个方向找...");
            }
        }
        lastExploreDist = dist;
    }

    // ===== 工具 =====
    private boolean canReachBlock(BlockPos pos) {
        double horizontalDist = Math.sqrt(
                Math.pow(pos.getX() + 0.5 - bot.getX(), 2) +
                        Math.pow(pos.getZ() + 0.5 - bot.getZ(), 2));
        double verticalDist = Math.abs(pos.getY() + 0.5 - (bot.getY() + bot.getBbHeight() / 2));
        return horizontalDist <= 5.0D && verticalDist <= 7.0D;
    }

    private boolean isOreBlock(BlockState state) {
        return state.is(BlockTags.COAL_ORES) || state.is(BlockTags.IRON_ORES) ||
                state.is(BlockTags.COPPER_ORES) || state.is(BlockTags.GOLD_ORES) ||
                state.is(BlockTags.LAPIS_ORES) || state.is(BlockTags.REDSTONE_ORES) ||
                state.is(BlockTags.DIAMOND_ORES) || state.is(BlockTags.EMERALD_ORES);
    }

    private void equipBestPickaxe() {
        ItemStack current = bot.getItemInHand(InteractionHand.MAIN_HAND);
        if (!current.isEmpty() && (current.is(Items.WOODEN_PICKAXE) || current.is(Items.STONE_PICKAXE) ||
                current.is(Items.IRON_PICKAXE) || current.is(Items.GOLDEN_PICKAXE) ||
                current.is(Items.DIAMOND_PICKAXE) || current.is(Items.NETHERITE_PICKAXE))) {
            return;
        }
        ItemStack bestPickaxe = bot.findAndRemoveTool(
                Items.NETHERITE_PICKAXE, Items.DIAMOND_PICKAXE, Items.GOLDEN_PICKAXE,
                Items.IRON_PICKAXE, Items.STONE_PICKAXE, Items.WOODEN_PICKAXE);
        if (!bestPickaxe.isEmpty()) {
            bot.setItemInHand(InteractionHand.MAIN_HAND, bestPickaxe);
        }
    }

    @Override
    public String getName() {
        return "Mine Ore";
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
}
