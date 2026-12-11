package com.jujin.harness.app.chat.event;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 聊天运行事件 — SAEP 风格信封 + 旧版扁平字段。
 *
 * <p>{@link #toWire()} 只输出 SAEP 信封；TUI 与后续 ACP 直接消费，不再维护旧
 * {@code status/text/index...} 兼容字段。
 */
public record ChatEvent(
    String event,
    String sessionId,
    String runId,
    String reasonId,
    String taskId,
    String agentName,
    long timestamp,
    Map<String, Object> payload
) {
    public ChatEvent {
        payload = payload == null ? Map.of() : Map.copyOf(payload);
    }

    public Map<String, Object> toWire() {
        var out = new LinkedHashMap<String, Object>();
        out.put("event", event);
        if (sessionId != null && !sessionId.isBlank()) out.put("sessionId", sessionId);
        if (runId != null && !runId.isBlank()) out.put("runId", runId);
        if (reasonId != null && !reasonId.isBlank()) out.put("reasonId", reasonId);
        if (taskId != null && !taskId.isBlank()) out.put("taskId", taskId);
        if (agentName != null && !agentName.isBlank()) out.put("agentName", agentName);
        out.put("timestamp", timestamp);
        out.put("payload", payload);
        return out;
    }
}
