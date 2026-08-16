package com.aibot.mod.task;

import com.aibot.mod.ConversationLogger;
import com.aibot.mod.entity.AiBotEntity;
import com.aibot.mod.entity.actions.ActionResult;
import com.aibot.mod.entity.actions.ChopTreeAction;
import com.aibot.mod.entity.actions.ThreatDetector;

/**
 * 砍树任务 — 使用已有的 ChopTreeAction 通过 coordinator 执行
 * 不做暂停恢复：被打断（威胁/新任务）直接终止，回报已砍数量
 */
public class ChopTask extends BaseTask {
    private final int count;
    private boolean started = false;
    private int tickSinceStart = 0;
    private int lastChoppedCount = 0; // 最新已砍数量（终止时回报用）

    public ChopTask(int count) {
        this.count = Math.max(1, count);
    }

    @Override
    public String getName() {
        return "砍树 x" + count;
    }

    @Override
    public void tick(AiBotEntity bot) {
        if (state != State.RUNNING) return;
        tickCount++;

        // 威胁检测：不暂停，检测到紧急威胁直接终止并回报已砍数量
        if (checkAndHandleThreat(bot)) {
            return;
        }

        if (!started) {
            started = true;
            tickSinceStart = tickCount;
            setStatus(bot, getName());
            if (!bot.coordinator.start("chop", new String[]{String.valueOf(count)}, bot)) {
                fail("无法开始砍树（附近没有树或路径不通）");
                ConversationLogger.logBotCommand("ChopTask 启动失败");
            } else {
                ConversationLogger.logBotCommand("ChopTask 启动: 砍 " + count + " 个木头");
            }
            return;
        }

        // 记录当前已砍数量（供终止时回报）
        lastChoppedCount = getChoppedCount(bot);

        // 直接 tick coordinator
        ActionResult result = bot.coordinator.tick(bot);
        if (result != null) {
            if (result.isSuccess()) {
                setStatus(bot, "砍树完成，共砍 " + lastChoppedCount + " 个");
                complete();
                ConversationLogger.logBotCommand("ChopTask 完成，已砍 " + lastChoppedCount);
            } else {
                fail(result.message + "（已砍 " + lastChoppedCount + " 个）");
                ConversationLogger.logBotCommand("ChopTask 失败: " + result.message);
            }
        } else if (tickCount - tickSinceStart > 6000) {
            bot.coordinator.stop(bot);
            fail("砍树超时（5分钟），已砍 " + lastChoppedCount + " 个");
        }
    }

    /** 覆盖威胁处理：不再暂停恢复，紧急威胁直接终止任务并回报已砍数量 */
    @Override
    protected boolean checkAndHandleThreat(AiBotEntity bot) {
        if (threatCheckCooldown > 0) {
            threatCheckCooldown--;
            return false;
        }
        threatCheckCooldown = 20;
        ThreatDetector.ThreatInfo threat = ThreatDetector.detectThreat(bot);
        if (threat != null && threat.isUrgent()) {
            lastChoppedCount = getChoppedCount(bot);
            bot.coordinator.stop(bot);
            fail("发现威胁，砍树终止，本次已砍 " + lastChoppedCount + " 个");
            return true;
        }
        return false;
    }

    /** 被新任务打断：直接终止并附带已砍数量 */
    @Override
    public void cancel(String reason) {
        if (state != State.RUNNING && state != State.PAUSED) return;
        state = State.FAILED;
        failReason = reason;
        statusMessage = reason;
        reportCancelled(reason + "（已砍 " + lastChoppedCount + " 个）");
    }

    /** 从 coordinator 当前动作读取已砍数量 */
    private int getChoppedCount(AiBotEntity bot) {
        if (bot.coordinator.getCurrentAction() instanceof ChopTreeAction act) {
            return act.getChopCount();
        }
        return lastChoppedCount;
    }
}
