package com.jujin.harness.app.chat.event;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.sse.SseEmitter;

/** SSE 事件出口：SAEP 信封 + 旧版扁平字段。 */
public final class SseChatEventSink implements ChatEventSink {
    private final SseEmitter emitter;

    public SseChatEventSink(SseEmitter emitter) {
        this.emitter = emitter;
    }

    @Override
    public void emit(ChatEvent event) throws Exception {
        synchronized (emitter) {
            emitter.send(JsonUtils.toJson(event.toWire()));
        }
    }
}
