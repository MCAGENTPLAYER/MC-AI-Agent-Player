package com.aibot.mod.entity.actions;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一动作结果协议。
 * 
 * 生命周期: ACCEPTED → STARTED → SUCCESS / FAILED / CANCELLED / TIMEOUT
 * 
 * 每个动作携带唯一的 actionId，贯穿 后端请求 → Mod 执行 → 结果回传 全链路。
 */
public class ActionResult {

    public enum Status {
        /** 后端已接收请求 */     ACCEPTED,
        /** 动作已开始执行 */      STARTED,
        /** 成功完成 */           SUCCESS,
        /** 执行失败 */           FAILED,
        /** 被取消 */            CANCELLED,
        /** 超时未完成 */         TIMEOUT
    }

    /** 动作唯一 ID（贯穿全链路） */
    public String actionId;

    /** 动作类型（chop / mine / craft / give / goto / sleep / eat / ...） */
    public String actionType;

    /** 执行状态 */
    public Status status;

    /** 失败原因（status == FAILED 时非空） */
    public String reason;

    /** 人类可读的结果描述 */
    public String message;

    /** 世界变化（方块破坏/放置等） */
    public Map<String, Object> worldChanges;

    /** 背包变化（获得/消耗的物品） */
    public Map<String, Object> inventoryChanges;

    public ActionResult(String actionId, String actionType, Status status, String reason, String message) {
        this.actionId = actionId;
        this.actionType = actionType;
        this.status = status;
        this.reason = reason;
        this.message = message;
        this.worldChanges = new LinkedHashMap<>();
        this.inventoryChanges = new LinkedHashMap<>();
    }

    public static ActionResult accepted(String actionId, String actionType) {
        return new ActionResult(actionId, actionType, Status.ACCEPTED, null, "动作已接收");
    }

    public static ActionResult started(String actionId, String actionType) {
        return new ActionResult(actionId, actionType, Status.STARTED, null, "动作已开始执行");
    }

    /** 快捷构造：成功 */
    public static ActionResult success(String actionId, String actionType, String message) {
        return new ActionResult(actionId, actionType, Status.SUCCESS, null, message);
    }

    /** 快捷构造：失败 */
    public static ActionResult failed(String actionId, String actionType, String reason) {
        return new ActionResult(actionId, actionType, Status.FAILED, reason, reason);
    }

    public static ActionResult cancelled(String actionId, String actionType, String reason) {
        return new ActionResult(actionId, actionType, Status.CANCELLED, reason, reason);
    }

    /** 快捷构造：超时 */
    public static ActionResult timeout(String actionId, String actionType) {
        return new ActionResult(actionId, actionType, Status.TIMEOUT, "超时未完成", actionType + "超时");
    }

    public boolean isTerminal() {
        return status == Status.SUCCESS || status == Status.FAILED
            || status == Status.CANCELLED || status == Status.TIMEOUT;
    }

    public boolean isSuccess() {
        return status == Status.SUCCESS;
    }

    public boolean isFailed() {
        return status == Status.FAILED || status == Status.TIMEOUT || status == Status.CANCELLED;
    }
}