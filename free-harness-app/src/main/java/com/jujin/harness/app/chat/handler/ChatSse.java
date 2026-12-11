package com.jujin.harness.app.chat.handler;

import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.event.ChatEventSink;
import com.jujin.harness.app.chat.event.ChatEvents;
import com.jujin.harness.market.DataUtils;

/** chat SSE 事件发送（B4 拆分；事件顺序与内容不变）。 */
final class ChatSse {

    private ChatSse() {}

    static String newRunId() {
        return "run_" + java.util.UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    static void startSse(ChatEventSink sink, String sessionId, String runId)
            throws Exception {
        sink.emit(ChatEvents.reset(sessionId, runId));
        sink.emit(ChatEvents.start(sessionId, runId));
    }

    static void sendResult(ChatEventSink sink, String sessionId, String runId,
                           ChatAgent.ChatResponse response) throws Exception {
        sink.emit(ChatEvents.result(sessionId, runId, ChatResponseJson.serializeResponse(response)));
    }

    static void sendBusy(ChatEventSink sink, String sessionId, String runId,
                         String message) {
        try {
            sink.emit(ChatEvents.error(sessionId, runId, message, "busy"));
        } catch (Exception ignored) { }
    }

    static void sendError(ChatEventSink sink, String sessionId, String runId, Exception e) {
        try {
            sink.emit(ChatEvents.error(sessionId, runId, DataUtils.errorMessage(e),
                com.jujin.harness.diagnosis.LlmErrors.code(
                    com.jujin.harness.diagnosis.LlmErrors.classify(e))));
        } catch (Exception ignored) { }
    }

    static void sendDone(ChatEventSink sink, String sessionId, String runId) {
        try {
            sink.emit(ChatEvents.done(sessionId, runId));
        } catch (Exception ignored) { }
    }
}
