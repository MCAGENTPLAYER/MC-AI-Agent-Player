package com.aibot.mod.entity.actions;

import com.aibot.mod.EnvironmentScanner;
import com.aibot.mod.entity.AiBotEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.registries.ForgeRegistries;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 定点挖掘动作 — 就近获取 N 个指定方块（零散获取，不挖矿道）。
 * <p>
 * 用于"我要几块石头/圆石"这类需求：扫描附近目标方块 → 导航 → 挖 → 计数 → 挖够完成。
 * 参数: args[0] = 目标方块名（如 stone/cobblestone）, args[1] = 数量（可选，默认1）
 * <p>
 * 与 MineTunnelAction（矿道模式）互补：矿道挖深矿，dig 挖零散。
 */
public class MineDigAction implements BotAction {
    private final AiBotEntity bot;
    private final String targetBlockName;
    private final int maxCount;

    private int minedCount = 0;
    private int mineProgress = 0;
    private BlockPos currentTarget = null;
    private int navStuckTicks = 0;
    private double lastNavDist = 0;
    private final List<BlockPos> visitedTargets = new ArrayList<>();
    private final List<BlockPos> candidates = new ArrayList<>();
    private int scanIndex = 0;
    private boolean scanning = false;
    private boolean scanExhausted = false;
    private boolean completed = false;
    private boolean failed = false;
    private String failReason = "";

    private static final int SCAN_RANGE = 14;   // 3D 扫描范围（含下方，支持垂直挖取）
    private static final int DIG_TIME = 25;      // 挖掘 tick（模拟破坏耗时）
    private static final int SCAN_SLICE = 300;   // 每 tick 视觉扫描的候选数（防止卡顿）

    public MineDigAction(AiBotEntity bot, String targetBlockName, int maxCount) {
        this.bot = bot;
        this.targetBlockName = targetBlockName;
        this.maxCount = Math.max(1, maxCount);
    }

    @Override
    public String getName() { return "mine_dig"; }

    @Override
    public boolean start(AiBotEntity bot) {
        completed = false;
        failed = false;
        failReason = "";
        minedCount = 0;
        mineProgress = 0;
        currentTarget = null;
        navStuckTicks = 0;
        lastNavDist = 0;
        visitedTargets.clear();

        if (targetBlockName == null || targetBlockName.isBlank()) {
            failed = true;
            failReason = "未指定目标方块";
            return false;
        }
        if (resolveBlock(targetBlockName) == null) {
            failed = true;
            failReason = "未知方块: " + targetBlockName;
            return false;
        }
        return true;
    }

    @Override
    public boolean tick(AiBotEntity bot) {
        if (completed || failed) return true;

        if (minedCount >= maxCount) {
            bot.setStatus("Digged " + minedCount + "/" + maxCount + " " + targetBlockName);
            completed = true;
            return true;
        }
        if (bot.isInventoryFull()) {
            failed = true;
            failReason = "背包已满";
            return true;
        }

        Block targetBlock = resolveBlock(targetBlockName);

        // 当前目标已被挖掉或无效 → 换下一个
        if (currentTarget != null) {
            BlockState state = bot.level().getBlockState(currentTarget);
            if (!state.is(targetBlock)) {
                currentTarget = null;
                mineProgress = 0;
            }
        }

        // 找下一个目标
        if (currentTarget == null) {
            BlockPos next = findNearestTarget(targetBlock);
            if (next == null) {
                bot.setStatus("No " + targetBlockName + " nearby (mined " + minedCount + ")");
                if (minedCount > 0) {
                    completed = true; // 已挖到一些，正常结束
                } else {
                    failed = true;
                    failReason = "附近没有 " + targetBlockName;
                }
                return true;
            }
            currentTarget = next;
        }

        // 导航到目标旁边/上方
        double distSq = bot.distanceToSqr(
                currentTarget.getX() + 0.5, currentTarget.getY() + 0.5, currentTarget.getZ() + 0.5);

        if (distSq > 4.5 * 4.5) {
            if (distSq > 64.0 * 64.0) {
                visitedTargets.add(currentTarget);
                currentTarget = null;
                return false;
            }
            if (navigateToPos(currentTarget)) {
                // 导航到达
            } else {
                bot.setStatus("Moving to " + targetBlockName + "...");
                return false;
            }
        }

        // 挖掘
        if (!canReachBlock(currentTarget)) {
            visitedTargets.add(currentTarget);
            currentTarget = null;
            return false;
        }

        bot.getNavigation().stop();
        bot.getLookControl().setLookAt(
                currentTarget.getX() + 0.5, currentTarget.getY() + 0.5, currentTarget.getZ() + 0.5);
        bot.swing(InteractionHand.MAIN_HAND);
        mineProgress++;

        if (mineProgress >= DIG_TIME) {
            bot.level().destroyBlock(currentTarget, true, bot);
            minedCount++;
            mineProgress = 0;
            visitedTargets.add(currentTarget);
            currentTarget = null;

            ItemStack tool = bot.getMainHandItem();
            if (!tool.isEmpty()) {
                tool.hurtAndBreak(1, bot, (e) -> {});
            }
            bot.setStatus("Mined " + minedCount + "/" + maxCount + " " + targetBlockName);
        }
        return false;
    }

    /** 扫描 3D 范围找最近的目标方块（含脚下/头顶，支持垂直挖取） */
    private BlockPos findNearestTarget(Block targetBlock) {
        BlockPos botPos = bot.blockPosition();
        BlockPos nearest = null;
        double minDist = Double.MAX_VALUE;

        for (int dx = -SCAN_RANGE; dx <= SCAN_RANGE; dx++) {
            for (int dy = -SCAN_RANGE; dy <= SCAN_RANGE; dy++) {
                for (int dz = -SCAN_RANGE; dz <= SCAN_RANGE; dz++) {
                    if (dx * dx + dz * dz > SCAN_RANGE * SCAN_RANGE) continue;
                    BlockPos pos = new BlockPos(botPos.getX() + dx, botPos.getY() + dy, botPos.getZ() + dz);
                    if (visitedTargets.contains(pos)) continue;
                    BlockState state = bot.level().getBlockState(pos);
                    if (state.is(targetBlock)) {
                        double dist = pos.distSqr(botPos);
                        if (dist < minDist) {
                            minDist = dist;
                            nearest = pos;
                        }
                    }
                }
            }
        }
        return nearest;
    }

    /** 导航到目标旁（若目标在脚下，导航到其上方的可站立位置） */
    private boolean navigateToPos(BlockPos target) {
        BlockPos standPos = target;
        // 目标在正下方时，导航到目标上方（站在上面挖脚下）
        if (target.equals(bot.blockPosition().below())) {
            standPos = target.above();
        }
        // 目标在正上方时，导航到目标下方
        if (target.equals(bot.blockPosition().above())) {
            standPos = target.below();
        }

        double dist = bot.distanceToSqr(standPos.getX() + 0.5, standPos.getY() + 0.5, standPos.getZ() + 0.5);
        if (dist <= 4.5 * 4.5) return true;

        if (bot.getNavigation().isInProgress()) {
            if (bot.getNavigation().isDone()) {
                double distAfter = bot.distanceToSqr(
                        standPos.getX() + 0.5, standPos.getY() + 0.5, standPos.getZ() + 0.5);
                if (distAfter <= 4.5 * 4.5) return true;
                bot.getNavigation().stop();
            }
            if (dist < lastNavDist - 0.05) {
                navStuckTicks = 0;
            } else {
                navStuckTicks++;
                if (navStuckTicks > 100) {
                    navStuckTicks = 0;
                    bot.getNavigation().stop();
                    return true;
                }
            }
            lastNavDist = dist;
            return false;
        }

        boolean started = bot.getNavigation().moveTo(
                standPos.getX() + 0.5, standPos.getY(), standPos.getZ() + 0.5, 1.0D);
        if (!started) {
            navStuckTicks++;
            if (navStuckTicks > 20) {
                navStuckTicks = 0;
                return true;
            }
            return false;
        }
        lastNavDist = dist;
        return false;
    }

    private boolean canReachBlock(BlockPos pos) {
        double horizontalDist = Math.sqrt(
                Math.pow(pos.getX() + 0.5 - bot.getX(), 2) +
                Math.pow(pos.getZ() + 0.5 - bot.getZ(), 2));
        double verticalDist = Math.abs(pos.getY() + 0.5 - (bot.getY() + bot.getBbHeight() / 2));
        double reach = 5.0D;
        double maxVerticalReach = 7.0D;
        return horizontalDist <= reach && verticalDist <= maxVerticalReach;
    }

    /** 解析方块名：注册名 / minecraft:前缀 / 英文 path / 显示名包含匹配 */
    private Block resolveBlock(String name) {
        String trimmed = name.trim().toLowerCase();
        if (trimmed.contains(":")) {
            Block b = ForgeRegistries.BLOCKS.getValue(ResourceLocation.tryParse(trimmed));
            if (b != null && b != net.minecraft.world.level.block.Blocks.AIR) return b;
        }
        Block prefixed = ForgeRegistries.BLOCKS.getValue(ResourceLocation.tryParse("minecraft:" + trimmed));
        if (prefixed != null && prefixed != net.minecraft.world.level.block.Blocks.AIR) return prefixed;

        // 精确 path 匹配
        for (var entry : ForgeRegistries.BLOCKS.getEntries()) {
            if (entry.getKey().location().getPath().equals(trimmed)) {
                return entry.getValue();
            }
        }
        // 显示名/包含匹配兜底
        for (var entry : ForgeRegistries.BLOCKS.getEntries()) {
            String displayName = entry.getValue().getName().getString().toLowerCase();
            if (displayName.contains(trimmed)) {
                return entry.getValue();
            }
        }
        return null;
    }

    @Override
    public boolean isCompleted() { return completed; }
    @Override
    public boolean isFailed() { return failed; }
    @Override
    public String getFailReason() { return failReason; }
    @Override
    public void stop(AiBotEntity bot) {
        bot.getNavigation().stop();
    }
}
