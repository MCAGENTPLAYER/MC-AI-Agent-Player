package com.aibot.mod.task;

import com.aibot.mod.ConversationLogger;
import com.aibot.mod.entity.AiBotEntity;
import com.aibot.mod.entity.actions.ActionResult;
import com.aibot.mod.entity.actions.BuildAction;
import net.minecraft.core.BlockPos;

import java.util.ArrayList;
import java.util.List;

/**
 * 建筑任务 — 按蓝图顺序放置多个方块。
 * 支持威胁中断：建造中检测到紧急威胁 → 暂停去战斗 → 打完继续盖。
 * 结果回传含放置数量（有方块缺失时会跳过，完成时报告实际放置数）。
 */
public class BuildTask extends BaseTask {
    private final List<BuildAction.PlaceTarget> targets;
    private boolean started = false;
    private int tickSinceStart = 0;

    public BuildTask(List<BuildAction.PlaceTarget> targets) {
        this.targets = targets != null ? targets : new ArrayList<>();
    }

    /** 从 "block x y z" 字符串数组解析蓝图 */
    public BuildTask(String[] blockSpecs) {
        this.targets = new ArrayList<>();
        if (blockSpecs != null) {
            for (String spec : blockSpecs) {
                String[] parts = spec.trim().split("\\s+");
                if (parts.length < 4) continue;
                try {
                    this.targets.add(new BuildAction.PlaceTarget(
                        parts[0],
                        new BlockPos(
                            Integer.parseInt(parts[1]),
                            Integer.parseInt(parts[2]),
                            Integer.parseInt(parts[3]))));
                } catch (NumberFormatException ignored) {}
            }
        }
    }

    @Override
    public String getName() {
        return "建造 x" + targets.size();
    }

    @Override
    public void tick(AiBotEntity bot) {
        if (state != State.RUNNING) return;
        tickCount++;

        // 威胁检测：建造中遇怪暂停去战斗，打完继续
        if (checkAndHandleThreat(bot)) {
            return;
        }

        if (!started) {
            started = true;
            tickSinceStart = tickCount;
            setStatus(bot, getName());
            if (targets.isEmpty()) {
                fail("蓝图没有有效方块");
                return;
            }
            String[] args = new String[targets.size()];
            for (int i = 0; i < targets.size(); i++) {
                BuildAction.PlaceTarget t = targets.get(i);
                args[i] = t.block + " " + t.pos.getX() + " " + t.pos.getY() + " " + t.pos.getZ();
            }
            if (!bot.coordinator.start("build", args, bot)) {
                fail("无法开始建造（参数无效）");
                ConversationLogger.logBotCommand("BuildTask 启动失败");
            } else {
                ConversationLogger.logBotCommand("BuildTask 启动: " + targets.size() + " 个方块");
            }
            return;
        }

        ActionResult result = bot.coordinator.tick(bot);
        if (result != null) {
            if (result.isSuccess()) {
                complete();
                ConversationLogger.logBotCommand("BuildTask 完成");
            } else {
                fail(result.message);
                ConversationLogger.logBotCommand("BuildTask 失败: " + result.message);
            }
        } else if (tickCount - tickSinceStart > 6000) {
            bot.coordinator.stop(bot);
            fail("建造超时（5分钟）");
        }
    }
}
