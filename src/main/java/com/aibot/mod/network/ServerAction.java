package com.aibot.mod.network;

import java.util.Map;

/**
 * 后端下发的动作指令（从旧 AiServerClient 提取的协议类型，独立成文件）。
 * 字段由后端 JSON 反序列化填充。
 */
public class ServerAction {
    public String type;
    public Map<String, Object> params;
    public String actionId;

    public ServerAction() {}
}
