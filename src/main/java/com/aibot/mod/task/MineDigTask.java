package com.aibot.mod.task;

import com.aibot.mod.ConversationLogger;
import com.aibot.mod.entity.AiBotEntity;
import com.aibot.mod.entity.actions.ActionResult;

/**
 * 定点挖掘任务 — 使用 coordinator 的 "mine_dig" 动作执行
 * 就近获取 N 个指定方块（零散获取，不挖矿道），如"挖几块圆石做熔炉"。
 */
public class MineDigTask extends BaseTask {
    private final String targetBlock;
    private final int count;
    private boolean started = false;
    private int tickSinceStart = 0;

    public MineDigTask(String targetBlock, int count) {
        this.targetBlock = targetBlock;
        this.count = Math.max(1, count);
    }

    @Override
    public String getName() {
        return "定点挖掘 " + targetBlock + " x" + count;
    }

    @Override
    public void tick(AiBotEntity bot) {
        if (state != State.RUNNING) return;
        tickCount++;

        if (!started) {
            started = true;
            tickSinceStart = tickCount;
            setStatus(bot, getName());
            if (!bot.coordinator.start("mine_dig", new String[]{targetBlock, String.valueOf(count)}, bot)) {
                fail("无法开始定点挖掘 " + targetBlock + "（附近没有或未知方块）");
                ConversationLogger.logBotCommand("MineDigTask 启动失败: " + targetBlock);
            } else {
                ConversationLogger.logBotCommand("MineDigTask 启动: " + getName());
            }
            return;
        }

        ActionResult result = bot.coordinator.tick(bot);
        if (result != null) {
            if (result.isSuccess()) {
                complete();
                ConversationLogger.logBotCommand("MineDigTask 完成: " + getName());
            } else {
                fail(result.message);
                ConversationLogger.logBotCommand("MineDigTask 失败: " + result.message);
            }
        } else if (tickCount - tickSinceStart > 6000) {
            bot.coordinator.stop(bot);
            fail("定点挖掘超时（5分钟）");
        }
    }
}
