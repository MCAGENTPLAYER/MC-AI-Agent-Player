package com.aibot.mod.entity.actions;

import com.aibot.mod.entity.AiBotEntity;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.List;

/**
 * 建筑蓝图动作 — 按序列放置多个方块（复用 PlaceBlockAction 的单块放置逻辑）
 *
 * 容错策略：背包缺方块 / 目标位置被占 → 跳过该块继续；导航或放置异常 → 整体失败。
 * 由 BuildTask 通过 coordinator 驱动（享受威胁中断：建造中遇怪暂停去战斗，打完继续盖）。
 */
public class BuildAction implements BotAction {
    private final AiBotEntity bot;
    private final List<PlaceTarget> targets;

    private int index = 0;
    private PlaceBlockAction current = null;
    private boolean completed = false;
    private boolean failed = false;
    private String failReason = "";
    private int placedCount = 0;

    public BuildAction(AiBotEntity bot, List<PlaceTarget> targets) {
        this.bot = bot;
        this.targets = targets != null ? targets : new ArrayList<>();
    }

    public int getPlacedCount() { return placedCount; }

    @Override
    public String getName() { return "build"; }

    @Override
    public boolean start(AiBotEntity bot) {
        completed = false;
        failed = false;
        index = 0;
        placedCount = 0;
        current = null;
        if (targets.isEmpty()) {
            failed = true;
            failReason = "蓝图为空";
            return false;
        }
        return true;
    }

    @Override
    public boolean tick(AiBotEntity bot) {
        if (completed || failed) return true;

        if (current == null) {
            if (index >= targets.size()) {
                completed = true;
                return true;
            }
            PlaceTarget t = targets.get(index);
            index++;
            PlaceBlockAction act = new PlaceBlockAction(bot, t.block, t.pos);
            if (!act.start(bot)) {
                // 背包缺方块等：跳过这一块，继续下一个
                return false;
            }
            current = act;
            return false;
        }

        if (current.isCompleted()) {
            placedCount++;
            current = null;
            return false;
        }
        if (current.isFailed()) {
            // 目标位置被占等：跳过
            current = null;
            return false;
        }

        current.tick(bot);
        return false;
    }

    @Override
    public void stop(AiBotEntity bot) {
        if (current != null) current.stop(bot);
        bot.getNavigation().stop();
    }

    @Override
    public boolean isCompleted() { return completed; }
    @Override
    public boolean isFailed() { return failed; }
    @Override
    public String getFailReason() { return failReason; }

    /** 单个放置目标：方块名 + 绝对坐标 */
    public static class PlaceTarget {
        public final String block;
        public final BlockPos pos;
        public PlaceTarget(String block, BlockPos pos) {
            this.block = block;
            this.pos = pos;
        }
    }
}
