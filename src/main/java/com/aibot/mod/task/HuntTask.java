package com.aibot.mod.task;

import com.aibot.mod.ConversationLogger;
import com.aibot.mod.entity.AiBotEntity;
import com.aibot.mod.entity.actions.ActionResult;

/**
 * 打猎任务 — 使用 coordinator 的 "hunt" 动作执行
 * 支持定向狩猎：targetType（如 sheep）+ count（杀够数量，0=不限）
 */
public class HuntTask extends BaseTask {
    private final String targetType;
    private final int count;
    private boolean started = false;
    private int tickSinceStart = 0;

    public HuntTask() {
        this(null, 0);
    }

    public HuntTask(String targetType, int count) {
        this.targetType = targetType;
        this.count = Math.max(0, count);
    }

    @Override
    public String getName() {
        String target = (targetType == null || targetType.isBlank()) ? "动物" : targetType;
        return count > 0 ? "打猎 " + target + " x" + count : "打猎";
    }

    @Override
    public void tick(AiBotEntity bot) {
        if (state != State.RUNNING) return;
        tickCount++;

        if (!started) {
            started = true;
            tickSinceStart = tickCount;
            setStatus(bot, getName());
            String[] args = new String[]{
                    (targetType == null || targetType.isBlank()) ? "" : targetType,
                    String.valueOf(count)};
            if (!bot.coordinator.start("hunt", args, bot)) {
                fail("无法开始打猎（附近没有动物）");
                ConversationLogger.logBotCommand("HuntTask 启动失败");
            } else {
                ConversationLogger.logBotCommand("HuntTask 启动: " + getName());
            }
            return;
        }

        ActionResult result = bot.coordinator.tick(bot);
        if (result != null) {
            if (result.isSuccess()) {
                complete();
                ConversationLogger.logBotCommand("HuntTask 完成");
            } else {
                fail(result.message);
                ConversationLogger.logBotCommand("HuntTask 失败: " + result.message);
            }
        } else if (tickCount - tickSinceStart > 6000) {
            bot.coordinator.stop(bot);
            fail("打猎超时（5分钟）");
        }
    }
}
