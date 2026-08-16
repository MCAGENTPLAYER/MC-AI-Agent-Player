package com.aibot.mod.task;

import com.aibot.mod.ConversationLogger;
import com.aibot.mod.entity.AiBotEntity;
import com.aibot.mod.entity.actions.ActionResult;

/**
 * 挖石头任务 — 通过 coordinator 执行
 * 只走 MineStoneAction（视野内露头石头采掘：扫描视线可见的石头挖取，不透视、不挖矿道）。
 */
public class MineStoneTask extends BaseTask {
    private final int count;
    private boolean started = false;
    private int tickSinceStart = 0;

    public MineStoneTask(int count) {
        this.count = Math.max(1, count);
    }

    @Override
    public String getName() {
        return "挖石头 x" + count;
    }

    @Override
    public void tick(AiBotEntity bot) {
        if (state != State.RUNNING) return;
        tickCount++;

        if (!started) {
            started = true;
            tickSinceStart = tickCount;
            setStatus(bot, getName());
            if (!bot.coordinator.start("mine_stone", new String[]{String.valueOf(count)}, bot)) {
                fail("无法开始挖石头（附近没有露头的石头）");
                ConversationLogger.logBotCommand("MineStoneTask 启动失败");
            } else {
                ConversationLogger.logBotCommand("MineStoneTask 启动: 挖石头 " + count);
            }
            return;
        }

        ActionResult result = bot.coordinator.tick(bot);
        if (result != null) {
            if (result.isSuccess()) {
                complete();
                ConversationLogger.logBotCommand("MineStoneTask 完成，已挖 " + count);
            } else {
                fail(result.message);
                ConversationLogger.logBotCommand("MineStoneTask 失败: " + result.message);
            }
        } else if (tickCount - tickSinceStart > 6000) {
            bot.coordinator.stop(bot);
            fail("挖石头超时（5分钟）");
        }
    }
}
