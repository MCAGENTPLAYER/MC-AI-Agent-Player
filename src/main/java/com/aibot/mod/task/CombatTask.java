package com.aibot.mod.task;

import com.aibot.mod.ConversationLogger;
import com.aibot.mod.entity.AiBotEntity;
import com.aibot.mod.entity.actions.ActionResult;

/**
 * 打怪任务 — 使用 coordinator 的 "combat" 动作执行
 * 自动管理血量：残血逃跑 → 进食回血 → 没食物回家睡觉
 */
public class CombatTask extends BaseTask {
    private boolean started = false;
    private int tickSinceStart = 0;

    @Override
    public String getName() { return "打怪"; }

    @Override
    public void tick(AiBotEntity bot) {
        if (state != State.RUNNING) return;
        tickCount++;

        if (!started) {
            started = true;
            tickSinceStart = tickCount;
            setStatus(bot, getName());
            if (!bot.coordinator.start("combat", new String[0], bot)) {
                fail("无法开始打怪（附近没有怪物）");
                ConversationLogger.logBotCommand("CombatTask 启动失败");
            } else {
                ConversationLogger.logBotCommand("CombatTask 启动");
            }
            return;
        }

        ActionResult result = bot.coordinator.tick(bot);
        if (result != null) {
            if (result.isSuccess()) {
                complete();
                ConversationLogger.logBotCommand("CombatTask 完成");
            } else {
                fail(result.message);
                ConversationLogger.logBotCommand("CombatTask 失败: " + result.message);
            }
        } else if (tickCount - tickSinceStart > 6000) {
            bot.coordinator.stop(bot);
            fail("打怪超时（5分钟）");
        }
    }
}
