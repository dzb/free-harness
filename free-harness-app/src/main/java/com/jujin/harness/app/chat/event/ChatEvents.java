package com.jujin.harness.app.chat.event;

import java.util.LinkedHashMap;
import java.util.Map;

/** 聊天事件工厂：事件名与 SAEP payload 的唯一映射点。 */
public final class ChatEvents {
    private ChatEvents() {}

    public static ChatEvent reset(String sessionId, String runId) {
        return event("system.reset", sessionId, runId, Map.of());
    }

    public static ChatEvent start(String sessionId, String runId) {
        return event("system.start", sessionId, runId, Map.of());
    }

    public static ChatEvent textStart(String sessionId, String runId, int index) {
        return event("message.start", sessionId, runId, Map.of("index", index));
    }

    public static ChatEvent textDelta(String sessionId, String runId, int index, String delta) {
        return event("message.delta", sessionId, runId,
            Map.of("index", index, "delta", delta == null ? "" : delta));
    }

    public static ChatEvent toolStart(String sessionId, String runId, int index,
                                      String callId, String tool, String argsSummary) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("index", index);
        payload.put("callId", callId);
        payload.put("name", tool);
        payload.put("args", argsSummary == null ? "" : argsSummary);
        return event("tool.start", sessionId, runId, payload);
    }

    public static ChatEvent toolEnd(String sessionId, String runId, int index,
                                    String callId, String tool, String summary,
                                    long elapsedMs, boolean isError) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("index", index);
        payload.put("callId", callId);
        payload.put("name", tool);
        payload.put("result", summary == null ? "" : summary);
        payload.put("isError", isError);
        payload.put("elapsedMs", elapsedMs);
        return event("tool.end", sessionId, runId, payload);
    }

    public static ChatEvent usage(String sessionId, String runId,
                                  long prompt, long cacheHit, long completion) {
        return event("usage.update", sessionId, runId,
            Map.of("prompt", prompt, "cacheHit", cacheHit, "completion", completion));
    }

    public static ChatEvent result(String sessionId, String runId, Map<String, Object> data) {
        return event("run.result", sessionId, runId, Map.of("data", data));
    }

    public static ChatEvent error(String sessionId, String runId, String message, String condition) {
        var payload = new LinkedHashMap<String, Object>();
        if (message != null) payload.put("message", message);
        if (condition != null) payload.put("condition", condition);
        return event("run.error", sessionId, runId, payload);
    }

    public static ChatEvent done(String sessionId, String runId) {
        return event("system.done", sessionId, runId, Map.of());
    }

    private static ChatEvent event(String event, String sessionId, String runId,
                                   Map<String, Object> payload) {
        return new ChatEvent(event, sessionId, runId, runId, null, "chat",
            System.currentTimeMillis(), payload);
    }
}
