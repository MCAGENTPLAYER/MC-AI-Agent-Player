package com.aibot.mod.task;

import com.aibot.mod.ConversationLogger;
import com.aibot.mod.entity.AiBotEntity;
import com.aibot.mod.entity.actions.ActionResult;
import com.aibot.mod.entity.actions.FarmAction;

/**
 * 种地任务 — 使用 FarmAction 通过 coordinator 执行
 * mode=plant 种地（可指定种子/数量），mode=harvest 收获（可指定作物），默认 all
 * 完成时回报统计（田块数/已种数/已收数）
 */
public class FarmTask extends BaseTask {
    private final String mode;
    private final String seed;
    private final int count;
    private final String crop;
    private boolean started = false;
    private int tickSinceStart = 0;
    private FarmAction lastAction = null;

    public FarmTask(String mode, String seed, int count, String crop) {
        this.mode = mode;
        this.seed = seed;
        this.count = Math.max(0, count);
        this.crop = crop;
    }

    @Override
    public String getName() {
        if ("harvest".equals(mode)) return "收获";
        return "种地";
    }

    @Override
    public void tick(AiBotEntity bot) {
        if (state != State.RUNNING) return;
        tickCount++;

        // 记录当前动作实例（coordinator.tick 完成后会被清理）
        if (bot.coordinator.getCurrentAction() instanceof FarmAction fa) {
            lastAction = fa;
        }

        if (!started) {
            started = true;
            tickSinceStart = tickCount;
            setStatus(bot, getName());
            String[] args = {mode == null ? "all" : mode,
                             seed == null ? "" : seed,
                             String.valueOf(count),
                             crop == null ? "" : crop};
            if (!bot.coordinator.start("farm", args, bot)) {
                fail("无法开始种地（附近没有耕地或种子）");
                ConversationLogger.logBotCommand("FarmTask 启动失败");
            } else {
                ConversationLogger.logBotCommand("FarmTask 启动: mode=" + mode + " seed=" + seed + " count=" + count);
            }
            return;
        }

        ActionResult result = bot.coordinator.tick(bot);
        if (result != null) {
            if (result.isSuccess()) {
                setStatus(bot, buildResultMessage());
                complete();
                ConversationLogger.logBotCommand("FarmTask 完成: " + buildResultMessage());
            } else {
                fail(result.message);
                ConversationLogger.logBotCommand("FarmTask 失败: " + result.message);
            }
        } else if (tickCount - tickSinceStart > 6000) {
            bot.coordinator.stop(bot);
            fail("种地超时（5分钟）");
        }
    }

    /** 从 FarmAction 统计回报结果 */
    private String buildResultMessage() {
        if (lastAction == null) return "农田工作完成";
        if ("plant".equals(mode)) {
            return "种地完成：空闲田 " + lastAction.getFarmlandTotal() + " 块，已种 " + lastAction.getPlantedCount() + " 块";
        }
        if ("harvest".equals(mode)) {
            return "收获完成：收了 " + lastAction.getHarvestedCount() + " 个作物";
        }
        return "农田工作完成：种 " + lastAction.getPlantedCount() + " 块，收 " + lastAction.getHarvestedCount() + " 个";
    }
}
