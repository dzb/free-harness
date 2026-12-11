package com.jujin.harness.app.chat.event;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 聊天运行事件 — SAEP 风格信封 + 旧版扁平字段。
 *
 * <p>{@link #toWire()} 同时输出 {@code event/payload/runId/reasonId} 和旧
 * {@code status/text/index...}，让旧 TUI/Web 客户端在迁移期继续工作。
 */
public record ChatEvent(
    String event,
    String sessionId,
    String runId,
    String reasonId,
    String taskId,
    String agentName,
    long timestamp,
    Map<String, Object> payload,
    Map<String, Object> legacy
) {
    public ChatEvent {
        payload = payload == null ? Map.of() : Map.copyOf(payload);
        legacy = legacy == null ? Map.of() : Map.copyOf(legacy);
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
        // 兼容旧客户端：status/index/text 等扁平字段保留到迁移结束。
        out.putAll(legacy);
        return out;
    }
}
