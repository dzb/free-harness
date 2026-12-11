package com.jujin.harness.app.chat.event;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ChatEventTest {

    @Test
    void textDeltaCarriesSaepEnvelope() {
        var wire = ChatEvents.textDelta("sess_1", "run_1", 2, "你好").toWire();
        assertEquals("message.delta", wire.get("event"));
        assertEquals("sess_1", wire.get("sessionId"));
        assertEquals("run_1", wire.get("runId"));
        assertEquals("run_1", wire.get("reasonId"));
        assertEquals("chat", wire.get("agentName"));
        assertEquals(Map.of("index", 2, "delta", "你好"), wire.get("payload"));
        assertFalse(wire.containsKey("status"), "SAEP-only：不再输出旧扁平字段");
        assertNotNull(wire.get("timestamp"));
    }

    @Test
    void toolPairSharesCallIdAndUsesSaepNames() {
        var start = ChatEvents.toolStart("s", "r", 3, "call-3", "get_quote", "{}").toWire();
        var end = ChatEvents.toolEnd("s", "r", 4, "call-3", "get_quote", "ok", 12,
            false).toWire();
        assertEquals("tool.start", start.get("event"));
        assertEquals("tool.end", end.get("event"));
        assertEquals("call-3", ((Map<?, ?>) start.get("payload")).get("callId"));
        assertEquals("call-3", ((Map<?, ?>) end.get("payload")).get("callId"));
        assertEquals(12L, ((Map<?, ?>) end.get("payload")).get("elapsedMs"));
        assertEquals(false, ((Map<?, ?>) end.get("payload")).get("isError"));
    }

    @Test
    void toolEndCarriesFailureStatus() {
        var failed = ChatEvents.toolEnd("s", "r", 1, "call-1", "web_search", "timeout", 200,
            true).toWire();
        assertEquals(true, ((Map<?, ?>) failed.get("payload")).get("isError"));
    }

    @Test
    void usageAndResultKeepBothPayloadLayers() {
        var usage = ChatEvents.usage("s", "r", 100, 20, 30).toWire();
        assertEquals("usage.update", usage.get("event"));
        assertEquals(100L, ((Map<?, ?>) usage.get("payload")).get("prompt"));

        var data = Map.<String, Object>of("type", "TEXT", "text", "ok");
        var result = ChatEvents.result("s", "r", data).toWire();
        assertEquals("run.result", result.get("event"));
        assertEquals(data, ((Map<?, ?>) result.get("payload")).get("data"));
    }

    @Test
    void resetAndStartAreSystemEvents() {
        assertEquals("system.reset", ChatEvents.reset("s", "r").toWire().get("event"));
        assertEquals("system.start", ChatEvents.start("s", "r").toWire().get("event"));
    }

    @Test
    void errorAndDoneKeepLegacyStatus() {
        var err = ChatEvents.error("s", "r", "boom", "busy").toWire();
        assertEquals("run.error", err.get("event"));
        assertEquals("boom", ((Map<?, ?>) err.get("payload")).get("message"));
        assertEquals("busy", ((Map<?, ?>) err.get("payload")).get("condition"));

        var done = ChatEvents.done("s", "r").toWire();
        assertEquals("system.done", done.get("event"));
    }
}
