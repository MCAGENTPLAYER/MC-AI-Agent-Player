package com.aibot.mod.ai;

import com.aibot.mod.network.ServerAction;
import com.aibot.mod.AiBotMod;
import com.aibot.mod.Config;
import com.aibot.mod.entity.actions.ActionResult;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

public class RemoteAIProvider implements AIProvider {

    private static final Gson GSON = new Gson();

    private WebSocketClient client;
    private String serverUrl;
    private boolean connected = false;
    private long lastPingTime = 0;
    private static final long PING_INTERVAL = 10000;
    private final ConcurrentLinkedQueue<String> messageQueue = new ConcurrentLinkedQueue<>();

    private final Map<String, CompletableFuture<AIResponse>> pendingRequests = new ConcurrentHashMap<>();
    private final Map<String, String> dynamicContexts = new ConcurrentHashMap<>();
    private long requestIdCounter = 0;

    /** 动作幂等账本：action_id → 最近一次终态结果 JSON（重发时直接重放，不重复执行） */
    private final Map<String, String> actionLedger = new ConcurrentHashMap<>();
    private static final int ACTION_LEDGER_MAX = 500;

    /** 断线期间的动作结果缓冲：重连后重放，保证结果不丢（至少一次语义） */
    private final ConcurrentLinkedQueue<String> resultOutbox = new ConcurrentLinkedQueue<>();
    private static final int RESULT_OUTBOX_MAX = 200;

    /** 服务端主动推送（无 request_id 的 chat）回调：bot 直接说话 / 执行动作（自主生活） */
    private java.util.function.Consumer<String> proactiveMessageHandler;
    private java.util.function.Consumer<List<AIProvider.ActionStep>> proactiveActionHandler;
    private java.util.function.BiFunction<String, Map<String, Object>, Map<String, Object>> queryHandler;

    public RemoteAIProvider() {
        this.serverUrl = Config.getServerUrl();
    }

    public void setProactiveHandlers(java.util.function.Consumer<String> messageHandler,
                                     java.util.function.Consumer<List<AIProvider.ActionStep>> actionHandler) {
        this.proactiveMessageHandler = messageHandler;
        this.proactiveActionHandler = actionHandler;
    }

    public void setQueryHandler(java.util.function.BiFunction<String, Map<String, Object>, Map<String, Object>> handler) {
        this.queryHandler = handler;
    }

    /** 发送查询结果回后端 */
    public void sendQueryResult(String action, Map<String, Object> result) {
        if (!isConnected()) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "query_result");
        payload.put("action", action != null ? action : "");
        payload.put("result", result != null ? result : Map.of());
        client.send(GSON.toJson(payload));
    }

    @Override
    public CompletableFuture<AIResponse> chat(String sender, String message, Map<String, Object> gameState,
                                              Map<String, Object> emotionState, Map<String, Object> personalityState) {
        String requestId = "req_" + (++requestIdCounter);
        CompletableFuture<AIResponse> future = new CompletableFuture<>();
        // 超时保护：后端不回复时自动失败，避免处理链永久卡死（游戏内后续消息永远排不上）
        CompletableFuture<AIResponse> timed = future.orTimeout(90, TimeUnit.SECONDS);
        pendingRequests.put(requestId, timed);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "chat");
        payload.put("message", message);
        payload.put("request_id", requestId);
        // 玩家名：后端据此按个体记关系（好感），缺省空串
        payload.put("player_name", sender != null ? sender : "");

        if (gameState != null && !gameState.isEmpty()) {
            payload.put("game_state", gameState);
        }
        if (emotionState != null && !emotionState.isEmpty()) {
            payload.put("emotion", emotionState);
        }
        if (personalityState != null && !personalityState.isEmpty()) {
            payload.put("personality", personalityState);
        }

        String json = GSON.toJson(payload);

        if (!isConnected()) {
            AiBotMod.LOGGER.warn("[RemoteAI] Not connected, queuing message");
            messageQueue.offer(json);
        } else {
            client.send(json);
            AiBotMod.LOGGER.debug("[RemoteAI] Sent chat: {}", message);
        }

        return future;
    }

    @Override
    public CompletableFuture<AIResponse> continueChat(List<AIProvider.ToolResult> toolResults) {
        String requestId = "req_" + (++requestIdCounter);
        CompletableFuture<AIResponse> future = new CompletableFuture<>();
        // 超时保护同上
        CompletableFuture<AIResponse> timed = future.orTimeout(90, TimeUnit.SECONDS);
        pendingRequests.put(requestId, timed);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "continue_chat");
        payload.put("request_id", requestId);

        List<Map<String, String>> results = new ArrayList<>();
        for (AIProvider.ToolResult r : toolResults) {
            Map<String, String> item = new LinkedHashMap<>();
            item.put("tool_call_id", r.toolCallId);
            item.put("content", r.content);
            results.add(item);
        }
        payload.put("tool_results", results);

        String json = GSON.toJson(payload);

        if (!isConnected()) {
            AiBotMod.LOGGER.warn("[RemoteAI] Not connected, cannot continue chat");
            future.complete(AIResponse.error("后端未连接"));
        } else {
            client.send(json);
            AiBotMod.LOGGER.debug("[RemoteAI] Sent continue_chat with {} results", toolResults.size());
        }

        return future;
    }

    @Override
    public boolean isConnected() {
        return connected && client != null && client.isOpen();
    }

    @Override
    public void disconnect() {
        if (client != null) {
            client.close();
            connected = false;
        }
        pendingRequests.forEach((id, future) -> future.complete(AIResponse.error("连接已断开")));
        pendingRequests.clear();
    }

    @Override
    public void setDynamicContext(String context) {
        if (context == null || context.isEmpty()) {
            dynamicContexts.remove("default");
        } else {
            dynamicContexts.put("default", context);
        }
    }

    @Override
    public void clearHistory() {
        sendStateUpdate(Map.of(), Map.of(), Map.of());
    }

    public void updateDynamicContext(String type, String data) {
        if (data == null || data.isEmpty()) {
            dynamicContexts.remove(type);
        } else {
            dynamicContexts.put(type, data);
        }
    }

    public void connect() {
        if (isConnected()) {
            AiBotMod.LOGGER.info("[RemoteAI] Already connected");
            return;
        }

        try {
            URI uri = new URI(serverUrl);
            client = new WebSocketClient(uri) {
                @Override
                public void onOpen(ServerHandshake handshake) {
                    connected = true;
                    lastPingTime = System.currentTimeMillis();
                    AiBotMod.LOGGER.info("[RemoteAI] Connected to server: {}", serverUrl);
                    sendPing();
                    flushMessageQueue();
                    flushResultOutbox();   // 重放断线期间缓冲的动作结果（至少一次语义）
                }

                @Override
                public void onMessage(String message) {
                    handleMessage(message);
                }

                @Override
                public void onClose(int code, String reason, boolean remote) {
                    connected = false;
                    AiBotMod.LOGGER.info("[RemoteAI] Disconnected: {} ({})", reason, code);
                    pendingRequests.forEach((id, future) -> {
                        if (!future.isDone()) {
                            future.complete(AIResponse.error("连接已断开"));
                        }
                    });
                    pendingRequests.clear();
                }

                @Override
                public void onError(Exception ex) {
                    connected = false;
                    AiBotMod.LOGGER.error("[RemoteAI] Error: {}", ex.getMessage());
                    pendingRequests.forEach((id, future) -> {
                        if (!future.isDone()) {
                            future.complete(AIResponse.error("连接错误: " + ex.getMessage()));
                        }
                    });
                    pendingRequests.clear();
                }
            };

            client.connect();
            AiBotMod.LOGGER.info("[RemoteAI] Connecting to: {}", serverUrl);
        } catch (URISyntaxException e) {
            AiBotMod.LOGGER.error("[RemoteAI] Invalid URL: {}", e.getMessage());
        }
    }

    public void tick() {
        if (!isConnected()) {
            connect();
            return;
        }

        long now = System.currentTimeMillis();
        if (now - lastPingTime > PING_INTERVAL) {
            sendPing();
            lastPingTime = now;
        }
    }

    public void sendStateUpdate(Map<String, Object> gameState,
                                Map<String, Object> emotion,
                                Map<String, Object> personality) {
        if (!isConnected()) {
            AiBotMod.LOGGER.warn("[RemoteAI] Not connected, cannot send state");
            return;
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "state_update");
        payload.put("game_state", gameState != null ? gameState : Map.of());
        payload.put("emotion", emotion != null ? emotion : Map.of());
        payload.put("personality", personality != null ? personality : Map.of());
        client.send(GSON.toJson(payload));
    }

    /** 上报动作执行结果（含 actionId 贯穿全链路）。
     *  终态结果入幂等账本；断线时缓冲到 outbox，重连后重放（至少一次语义）。 */
    public void sendActionResult(ActionResult result) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "action_result");
        Map<String, Object> resultMap = new LinkedHashMap<>();
        resultMap.put("action_id", result.actionId != null ? result.actionId : "");
        resultMap.put("type", result.actionType != null ? result.actionType : "");
        resultMap.put("status", result.status.name().toLowerCase());
        resultMap.put("reason", result.reason != null ? result.reason : "");
        resultMap.put("message", result.message != null ? result.message : "");
        resultMap.put("world_changes", result.worldChanges != null ? result.worldChanges : Map.of());
        resultMap.put("inventory_changes", result.inventoryChanges != null ? result.inventoryChanges : Map.of());
        payload.put("result", resultMap);
        String json = GSON.toJson(payload);
        // 幂等账本：终态结果入账（重发对账/幂等重放用）
        if (result.isTerminal()) {
            recordLedger(result.actionId, json);
        }
        if (!isConnected()) {
            AiBotMod.LOGGER.warn("[RemoteAI] Not connected, buffering action result for replay");
            bufferResult(json);
            return;
        }
        client.send(json);
        AiBotMod.LOGGER.info("[RemoteAI] Sent action result: {} {} {}",
            result.actionType, result.status, result.message);
    }

    /** 终态结果入幂等账本（上限保护，满则丢最旧） */
    private void recordLedger(String actionId, String json) {
        if (actionId == null || actionId.isEmpty()) return;
        if (actionLedger.size() >= ACTION_LEDGER_MAX) {
            var it = actionLedger.keySet().iterator();
            if (it.hasNext()) actionLedger.remove(it.next());
        }
        actionLedger.put(actionId, json);
    }

    /** 断线缓冲动作结果（上限保护，满则丢最旧） */
    private void bufferResult(String json) {
        if (resultOutbox.size() >= RESULT_OUTBOX_MAX) {
            resultOutbox.poll();
        }
        resultOutbox.offer(json);
    }

    /** 重连后重放缓冲的动作结果 */
    private void flushResultOutbox() {
        String json;
        while ((json = resultOutbox.poll()) != null) {
            client.send(json);
            AiBotMod.LOGGER.info("[RemoteAI] Replayed buffered action result");
        }
    }

    /** 上报即时游戏事件（死亡/建筑等，事件驱动通道，不等轮询） */
    public void sendGameEvent(Map<String, Object> event) {
        if (!isConnected()) {
            AiBotMod.LOGGER.warn("[RemoteAI] Not connected, cannot send game event");
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "game_event");
        payload.put("event", event != null ? event : Map.of());
        client.send(GSON.toJson(payload));
        AiBotMod.LOGGER.info("[RemoteAI] Sent game event: {}", event);
    }

    private void sendPing() {
        if (!isConnected()) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", "ping");
        client.send(GSON.toJson(payload));
    }

    private void flushMessageQueue() {
        String message;
        while ((message = messageQueue.poll()) != null) {
            client.send(message);
            AiBotMod.LOGGER.info("[RemoteAI] Sent queued message");
        }
    }

    private void handleMessage(String message) {
        try {
            AiBotMod.LOGGER.debug("[RemoteAI] Received: {}", message);

            if (message.contains("pong")) {
                lastPingTime = System.currentTimeMillis();
                return;
            }

            JsonObject json = GSON.fromJson(message, JsonObject.class);

            if (json.has("request_id")) {
                String requestId = json.get("request_id").isJsonNull() ? null : json.get("request_id").getAsString();
                CompletableFuture<AIResponse> future = pendingRequests.remove(requestId);
                if (future != null) {
                    String reply = json.has("reply") && !json.get("reply").isJsonNull() ? json.get("reply").getAsString() : "";
                    String thought = json.has("thought") && !json.get("thought").isJsonNull() ? json.get("thought").getAsString() : null;

                    List<AIProvider.ActionStep> actions = new ArrayList<>();
                    if (json.has("actions") && json.get("actions").isJsonArray()) {
                        JsonArray actionsArray = json.getAsJsonArray("actions");
                        for (int i = 0; i < actionsArray.size(); i++) {
                            JsonObject actionObj = actionsArray.get(i).getAsJsonObject();
                                String type = actionObj.has("type") && !actionObj.get("type").isJsonNull() ? actionObj.get("type").getAsString() : "";
                                Map<String, Object> params = new LinkedHashMap<>();
                                if (actionObj.has("params") && actionObj.get("params").isJsonObject()) {
                                    JsonObject paramsObj = actionObj.getAsJsonObject("params");
                                    for (var entry : paramsObj.entrySet()) {
                                        params.put(entry.getKey(), toJavaValue(entry.getValue()));
                                    }
                                }
                                String actionId = actionObj.has("action_id") && !actionObj.get("action_id").isJsonNull() ? actionObj.get("action_id").getAsString() : null;
                                actions.add(new AIProvider.ActionStep(type, params, null, actionId));
                            }
                        }
                        actions = dedupActions(actions);   // 幂等：已执行过的动作直接重放结果

                        future.complete(AIResponse.success(reply, actions, thought));
                }
            } else if (json.has("type") && !json.get("type").isJsonNull() && "chat".equals(json.get("type").getAsString())) {
                String reply = json.has("reply") && !json.get("reply").isJsonNull() ? json.get("reply").getAsString() : "";

                List<AIProvider.ActionStep> actions = new ArrayList<>();
                if (json.has("actions") && json.get("actions").isJsonArray()) {
                    JsonArray actionsArray = json.getAsJsonArray("actions");
                    for (int i = 0; i < actionsArray.size(); i++) {
                        JsonObject actionObj = actionsArray.get(i).getAsJsonObject();
                            String type = actionObj.has("type") && !actionObj.get("type").isJsonNull() ? actionObj.get("type").getAsString() : "";
                            Map<String, Object> params = new LinkedHashMap<>();
                            if (actionObj.has("params") && actionObj.get("params").isJsonObject()) {
                                JsonObject paramsObj = actionObj.getAsJsonObject("params");
                                for (var entry : paramsObj.entrySet()) {
                                    params.put(entry.getKey(), toJavaValue(entry.getValue()));
                                }
                            }
                            String actionId = actionObj.has("action_id") && !actionObj.get("action_id").isJsonNull() ? actionObj.get("action_id").getAsString() : null;
                            actions.add(new AIProvider.ActionStep(type, params, null, actionId));
                    }
                }
                List<AIProvider.ActionStep> filtered = dedupActions(actions);   // 幂等：已执行过的动作直接重放结果

                if (!pendingRequests.isEmpty()) {
                    // 有等待中的问答请求：把该响应分发给它们
                    pendingRequests.forEach((id, future) -> {
                        if (!future.isDone()) {
                            future.complete(AIResponse.success(reply, filtered, null));
                        }
                    });
                    pendingRequests.clear();
                } else {
                    // 服务端主动推送（自主生活）：bot 直接说话 + 执行动作
                    if (proactiveMessageHandler != null && reply != null && !reply.isEmpty()) {
                        proactiveMessageHandler.accept(reply);
                    }
                    if (proactiveActionHandler != null && !filtered.isEmpty()) {
                        proactiveActionHandler.accept(filtered);
                    }
                }
            } else if (json.has("type") && !json.get("type").isJsonNull() && "query".equals(json.get("type").getAsString())) {
                // 后端主动查询请求（scan_environment / check_inventory 等）
                String action = json.has("action") && !json.get("action").isJsonNull() ? json.get("action").getAsString() : "";
                Map<String, Object> params = new LinkedHashMap<>();
                if (json.has("params") && json.get("params").isJsonObject()) {
                    JsonObject paramsObj = json.getAsJsonObject("params");
                    for (var entry : paramsObj.entrySet()) {
                        params.put(entry.getKey(), toJavaValue(entry.getValue()));
                    }
                }
                if (queryHandler != null) {
                    try {
                        Map<String, Object> result = queryHandler.apply(action, params);
                        sendQueryResult(action, result);
                    } catch (Exception e) {
                        AiBotMod.LOGGER.error("[RemoteAI] Query handler error: {}", e.getMessage());
                        sendQueryResult(action, Map.of("error", e.getMessage()));
                    }
                }
            } else if (json.has("type") && !json.get("type").isJsonNull() && "query_actions".equals(json.get("type").getAsString())) {
                // 后端重连对账：查询动作真实状态（账本里查，MOD 不记得的返回 unknown）
                JsonArray actionArray = json.has("actions") && json.get("actions").isJsonArray()
                        ? json.getAsJsonArray("actions") : new JsonArray();
                JsonObject resp = new JsonObject();
                resp.addProperty("type", "query_actions_result");
                if (json.has("request_id") && !json.get("request_id").isJsonNull()) {
                    resp.addProperty("request_id", json.get("request_id").getAsString());
                }
                JsonArray results = new JsonArray();
                for (int i = 0; i < actionArray.size(); i++) {
                    JsonObject item = new JsonObject();
                    String actionId = "";
                    if (actionArray.get(i).isJsonObject() && actionArray.get(i).getAsJsonObject().has("action_id")) {
                        actionId = actionArray.get(i).getAsJsonObject().get("action_id").getAsString();
                    }
                    item.addProperty("action_id", actionId);
                    String prev = actionLedger.get(actionId);
                    if (prev != null) {
                        try {
                            JsonObject prevObj = GSON.fromJson(prev, JsonObject.class);
                            JsonObject resultObj = prevObj.has("result") && prevObj.get("result").isJsonObject()
                                    ? prevObj.getAsJsonObject("result") : null;
                            if (resultObj != null) {
                                item.addProperty("status", resultObj.has("status") ? resultObj.get("status").getAsString() : "unknown");
                                if (resultObj.has("message")) item.addProperty("message", resultObj.get("message").getAsString());
                                if (resultObj.has("reason")) item.addProperty("reason", resultObj.get("reason").getAsString());
                            } else {
                                item.addProperty("status", "unknown");
                            }
                        } catch (Exception e) {
                            item.addProperty("status", "unknown");
                        }
                    } else {
                        item.addProperty("status", "unknown");
                        item.addProperty("message", "MOD 无此动作记录");
                    }
                    results.add(item);
                }
                resp.add("actions", results);
                client.send(GSON.toJson(resp));
                AiBotMod.LOGGER.info("[RemoteAI] Replied query_actions with {} records", results.size());
            }

        } catch (Exception e) {
            AiBotMod.LOGGER.error("[RemoteAI] Failed to parse message: {}", e.getMessage());
            pendingRequests.forEach((id, future) -> {
                if (!future.isDone()) {
                    future.complete(AIResponse.error("消息解析失败: " + e.getMessage()));
                }
            });
            pendingRequests.clear();
        }
    }

    /** 幂等过滤：账本里已有终态结果的动作不重复执行，直接重放上次结果 */
    private List<AIProvider.ActionStep> dedupActions(List<AIProvider.ActionStep> actions) {
        if (actions == null || actions.isEmpty()) return actions;
        List<AIProvider.ActionStep> toExecute = new ArrayList<>();
        for (AIProvider.ActionStep a : actions) {
            if (a.actionId != null && !a.actionId.isEmpty()) {
                String prev = actionLedger.get(a.actionId);
                if (prev != null) {
                    client.send(prev);
                    AiBotMod.LOGGER.info("[RemoteAI] Idempotent replay of action {} result", a.actionId);
                    continue;
                }
            }
            toExecute.add(a);
        }
        return toExecute;
    }

    /** 把 Gson JsonElement 转成 Java 原生类型（数字保留 Number，供执行端 int/double 转换） */
    private static Object toJavaValue(com.google.gson.JsonElement el) {
        if (el == null || el.isJsonNull()) return null;
        if (el.isJsonPrimitive()) {
            var p = el.getAsJsonPrimitive();
            if (p.isNumber()) return p.getAsNumber();
            if (p.isBoolean()) return p.getAsBoolean();
            return p.getAsString();
        }
        if (el.isJsonArray()) {
            List<Object> list = new ArrayList<>();
            for (var item : el.getAsJsonArray()) list.add(toJavaValue(item));
            return list;
        }
        if (el.isJsonObject()) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (var entry : el.getAsJsonObject().entrySet()) map.put(entry.getKey(), toJavaValue(entry.getValue()));
            return map;
        }
        return el.getAsString();
    }
}