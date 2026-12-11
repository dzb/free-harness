package com.jujin.harness.app.chat.event;

import java.util.LinkedHashMap;
import java.util.Map;

/** 聊天事件工厂：事件名、SAEP payload 与旧版扁平字段的唯一映射点。 */
public final class ChatEvents {
    private ChatEvents() {}

    public static ChatEvent reset(String sessionId, String runId) {
        return event("system.reset", sessionId, runId, null,
            Map.of(), legacy("reset", runId));
    }

    public static ChatEvent start(String sessionId, String runId) {
        return event("system.start", sessionId, runId, null,
            Map.of(), legacy("start", runId));
    }

    public static ChatEvent textStart(String sessionId, String runId, int index) {
        var payload = Map.<String, Object>of("index", index);
        var old = legacy("block_start", runId);
        old.put("index", index);
        old.put("blockType", "text");
        return event("message.start", sessionId, runId, null, payload, old);
    }

    public static ChatEvent textDelta(String sessionId, String runId, int index, String delta) {
        var payload = Map.<String, Object>of("index", index, "delta", delta == null ? "" : delta);
        var old = legacy("block_delta", runId);
        old.put("index", index);
        old.put("text", delta == null ? "" : delta);
        return event("message.delta", sessionId, runId, null, payload, old);
    }

    public static ChatEvent toolStart(String sessionId, String runId, int index,
                                      String callId, String tool, String argsSummary) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("index", index);
        payload.put("callId", callId);
        payload.put("name", tool);
        payload.put("args", argsSummary == null ? "" : argsSummary);
        var old = legacy("block_start", runId);
        old.put("index", index);
        old.put("blockType", "tool_use");
        old.put("tool", tool);
        old.put("argsSummary", argsSummary == null ? "" : argsSummary);
        return event("tool.start", sessionId, runId, null, payload, old);
    }

    public static ChatEvent toolEnd(String sessionId, String runId, int index,
                                    String callId, String tool, String summary, long elapsedMs,
                                    boolean isError, String toolStatus) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("index", index);
        payload.put("callId", callId);
        payload.put("name", tool);
        payload.put("result", summary == null ? "" : summary);
        payload.put("isError", isError);
        payload.put("elapsedMs", elapsedMs);
        var old = legacy("block_start", runId);
        old.put("index", index);
        old.put("blockType", "tool_result");
        old.put("tool", tool);
        old.put("summary", summary == null ? "" : summary);
        old.put("elapsedMs", elapsedMs);
        old.put("toolStatus", toolStatus == null ? "" : toolStatus);
        return event("tool.end", sessionId, runId, null, payload, old);
    }

    public static ChatEvent usage(String sessionId, String runId,
                                  long prompt, long cacheHit, long completion) {
        var payload = Map.<String, Object>of(
            "prompt", prompt, "cacheHit", cacheHit, "completion", completion);
        var old = legacy("usage", runId);
        old.putAll(payload);
        return event("usage.update", sessionId, runId, null, payload, old);
    }

    public static ChatEvent result(String sessionId, String runId, Map<String, Object> data) {
        var payload = Map.<String, Object>of("data", data);
        var old = legacy("result", runId);
        old.put("data", data);
        return event("run.result", sessionId, runId, null, payload, old);
    }

    public static ChatEvent error(String sessionId, String runId, String message, String condition) {
        var payload = new LinkedHashMap<String, Object>();
        if (message != null) payload.put("message", message);
        if (condition != null) payload.put("condition", condition);
        var old = legacy("error", runId);
        old.putAll(payload);
        return event("run.error", sessionId, runId, null, payload, old);
    }

    public static ChatEvent done(String sessionId, String runId) {
        return event("system.done", sessionId, runId, null,
            Map.of(), legacy("done", runId));
    }

    private static Map<String, Object> legacy(String status, String runId) {
        var m = new LinkedHashMap<String, Object>();
        m.put("status", status);
        if (runId != null && !runId.isBlank()) m.put("runId", runId);
        return m;
    }

    private static ChatEvent event(String event, String sessionId, String runId,
                                   String taskId, Map<String, Object> payload,
                                   Map<String, Object> legacy) {
        return new ChatEvent(event, sessionId, runId, runId, taskId, "chat",
            System.currentTimeMillis(), payload, legacy);
    }
}
