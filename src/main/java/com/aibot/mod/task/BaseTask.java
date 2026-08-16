package com.aibot.mod.task;

import com.aibot.mod.entity.AiBotEntity;
import com.aibot.mod.entity.actions.ActionResult;
import com.aibot.mod.entity.actions.ThreatDetector;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.monster.Monster;

/**
 * 任务基类 — 所有引擎任务的抽象框架
 * 每个任务是一个状态机，由 Bot 的 AI 循环驱动的 tick()
 * 任务完成/失败时会把结果回传给 aicore-lite（结果回传闭环：她知道自己干了什么、得到了什么）
 */
public abstract class BaseTask {

    public enum State { RUNNING, COMPLETED, FAILED, PAUSED }

    /** 任务结果上报器（由 BotController 挂载，把结果发给后端） */
    @FunctionalInterface
    public interface ResultReporter {
        void report(ActionResult result);
    }

    private static ResultReporter resultReporter = null;

    /** 挂载结果上报器（服务启动时调用一次） */
    public static void setResultReporter(ResultReporter reporter) {
        resultReporter = reporter;
    }

    protected State state = State.RUNNING;
    protected String failReason = "";
    protected String statusMessage = "";
    protected int tickCount = 0;           // 状态内计时器
    protected int stuckTimer = 0;          // 导航超时计时器

    /** 动作唯一 ID（从后端请求贯穿到结果回传） */
    protected String actionId = null;

    // === 威胁检测相关 ===
    /** 是否启用威胁检测（默认启用，子类可覆盖） */
    protected boolean threatDetectionEnabled = true;
    /** 威胁检测冷却（避免频繁检测） */
    protected int threatCheckCooldown = 0;
    /** 当前威胁信息 */
    protected ThreatDetector.ThreatInfo currentThreat = null;
    /** 被中断前的任务状态（用于恢复） */
    protected Object savedState = null;

    /** 设置动作 ID（由 BotController 在分配任务时调用） */
    public void setActionId(String actionId) {
        this.actionId = actionId;
    }

    public String getActionId() {
        return actionId;
    }

    /** 每个 AI tick 调用 */
    public abstract void tick(AiBotEntity bot);

    /** 任务名称（显示用） */
    public abstract String getName();

    /**
     * 动作类型（回传给后端的类型名）：类名去掉 Task 后缀转小写
     * ChopTask → chop，MineTask → mine，CraftTask → craft ...
     */
    public String getActionType() {
        String cn = getClass().getSimpleName();
        if (cn.endsWith("Task")) cn = cn.substring(0, cn.length() - 4);
        return cn.toLowerCase();
    }

    public State getState() { return state; }
    public boolean isDone() { return state != State.RUNNING && state != State.PAUSED; }
    public boolean isSuccess() { return state == State.COMPLETED; }
    public boolean isPaused() { return state == State.PAUSED; }
    public String getFailReason() { return failReason; }
    public String getStatusMessage() { return statusMessage; }

    /**
     * 检查威胁并处理中断
     * @return true 如果检测到威胁并已中断任务
     */
    protected boolean checkAndHandleThreat(AiBotEntity bot) {
        if (!threatDetectionEnabled) return false;
        
        // 冷却检测
        if (threatCheckCooldown > 0) {
            threatCheckCooldown--;
            return false;
        }
        
        // 每20tick检测一次（1秒）
        threatCheckCooldown = 20;
        
        ThreatDetector.ThreatInfo threat = ThreatDetector.detectThreat(bot);
        if (threat == null) {
            currentThreat = null;
            return false;
        }
        
        currentThreat = threat;
        
        // 紧急威胁：立即中断
        if (threat.isUrgent()) {
            pauseForCombat(bot, threat);
            return true;
        }
        
        // 普通威胁：完成当前动作后处理（子类可覆盖此逻辑）
        onNormalThreatDetected(bot, threat);
        return false;
    }
    
    /**
     * 暂停任务进入战斗状态
     */
    protected void pauseForCombat(AiBotEntity bot, ThreatDetector.ThreatInfo threat) {
        // 保存当前状态
        savedState = saveTaskState();
        
        // 暂停当前任务
        state = State.PAUSED;
        
        // 通知玩家
        say(bot, "发现威胁！暂停任务，准备战斗！");
        
        // 启动战斗动作
        bot.coordinator.stop(bot);
        bot.coordinator.start("combat", new String[]{}, bot);
    }
    
    /**
     * 普通威胁检测回调（子类可覆盖）
     */
    protected void onNormalThreatDetected(AiBotEntity bot, ThreatDetector.ThreatInfo threat) {
        // 默认行为：继续当前任务，但提高警觉
    }
    
    /**
     * 保存任务状态（子类覆盖以实现状态保存）
     */
    protected Object saveTaskState() {
        return null;
    }
    
    /**
     * 恢复任务状态（子类覆盖以实现状态恢复）
     */
    protected void restoreTaskState(Object savedState) {
    }
    
    /**
     * 检查是否可以恢复任务（威胁已清除）
     */
    public boolean canResumeTask(AiBotEntity bot) {
        if (state != State.PAUSED) return false;
        
        // 检查威胁是否还在
        ThreatDetector.ThreatInfo threat = ThreatDetector.detectThreat(bot);
        if (threat == null) {
            return true;
        }
        
        // 威胁还在，继续战斗
        return false;
    }
    
    /**
     * 恢复任务执行
     */
    public void resumeTask(AiBotEntity bot) {
        if (state != State.PAUSED) return;
        
        // 恢复状态
        restoreTaskState(savedState);
        savedState = null;
        currentThreat = null;
        
        // 恢复运行状态
        state = State.RUNNING;
        
        say(bot, "威胁已清除，继续任务...");
    }

    /** 上报任务结果给后端（含 actionId 贯穿全链路） */
    private void reportToBackend(boolean success) {
        if (resultReporter == null) return;
        try {
            String msg = success
                ? (statusMessage != null && !statusMessage.isEmpty() ? statusMessage : getName())
                : (failReason != null && !failReason.isEmpty() ? failReason : getName() + "失败");
            ActionResult result = success
                ? ActionResult.success(actionId, getActionType(), msg)
                : ActionResult.failed(actionId, getActionType(), msg);
            resultReporter.report(result);
        } catch (Exception ignored) {
            // 上报失败不影响任务本身
        }
    }

    protected void complete() {
        state = State.COMPLETED;
        reportToBackend(true);
    }

    protected void fail(String reason) {
        state = State.FAILED;
        failReason = reason;
        statusMessage = reason;
        reportToBackend(false);
    }

    /** 取消任务（被新任务打断等）：回执 CANCELLED 终态，避免后端永久等待超时 */
    public void cancel(String reason) {
        if (state != State.RUNNING && state != State.PAUSED) return;
        state = State.FAILED;
        failReason = reason;
        statusMessage = reason;
        reportCancelled(reason);
    }

    /** 上报取消结果给后端（子类在自定义终止流程里复用，如 ChopTask 威胁终止附带已砍数量） */
    protected void reportCancelled(String reason) {
        if (resultReporter != null) {
            try {
                resultReporter.report(ActionResult.cancelled(actionId, getActionType(), reason));
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 导航到目标位置，返回 true 表示已到达（距离<2.5格）
     */
    protected boolean navigateTo(AiBotEntity bot, double x, double y, double z, double speed) {
        double dist = bot.distanceToSqr(x, y, z);
        if (dist < 2.5) {
            bot.getNavigation().stop();
            stuckTimer = 0;
            return true;
        }
        stuckTimer++;
        // 首帧立即导航，之后每1秒刷新一次
        if (stuckTimer == 1 || stuckTimer % 20 == 0) {
            bot.getNavigation().moveTo(x, y, z, speed);
        }
        return false;
    }

    /**
     * 看向目标
     */
    protected void lookAt(AiBotEntity bot, double x, double y, double z) {
        bot.getLookControl().setLookAt(x, y, z);
    }

    protected void setStatus(AiBotEntity bot, String msg) {
        statusMessage = msg;
        bot.setCustomName(Component.literal(msg));
    }

    /** 让 Bot 在聊天栏发言 */
    protected void say(AiBotEntity bot, String msg) {
        if (bot.getServer() != null) {
            String name = bot.getName().getString();
            bot.getServer().getPlayerList().broadcastSystemMessage(
                Component.literal("\u00a7e[" + name + "]\u00a7f " + msg), false);
        }
    }

    /** 停止移动（让 Bot 原地不动） */
    protected void stopMoving(AiBotEntity bot) {
        bot.getNavigation().stop();
    }
}
