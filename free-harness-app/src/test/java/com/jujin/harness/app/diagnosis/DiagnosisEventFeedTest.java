package com.jujin.harness.app.diagnosis;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 诊断完成事件流：载荷形状、游标增量。 */
class DiagnosisEventFeedTest {

    @Test
    void emitCarriesDonePayload() {
        var feed = new DiagnosisEventFeed();
        var e = feed.emit("600519", "BUY", new java.math.BigDecimal("0.82"), "600519@2026-11-20",
            false, null);

        assertEquals("diagnosis.done", e.get("type"));
        assertEquals("600519", e.get("code"));
        assertEquals("BUY", e.get("decision"));
        assertEquals(new java.math.BigDecimal("0.82"), e.get("confidence"));
        assertEquals("600519@2026-11-20", e.get("diagId"));
        assertEquals(1L, e.get("seq"));
    }

    @Test
    void emitCarriesOptionalStockNameForTui() {
        var feed = new DiagnosisEventFeed();
        var e = feed.emit("600519", "贵州茅台", "BUY", 0.82, "x", false, null);
        assertEquals("贵州茅台", e.get("name"));
    }

    @Test
    void failedEventIsTaggedAndCarriesError() {
        var feed = new DiagnosisEventFeed();
        var e = feed.emit("600519", null, null, null, true, "LLM 超时");
        assertEquals("diagnosis.failed", e.get("type"));
        assertEquals("LLM 超时", e.get("error"));
    }

    @Test
    void cursorIncrementsAndSinceReturnsOnlyNew() {
        var feed = new DiagnosisEventFeed();
        feed.emit("600519", "BUY", 0.8, "a", false, null);
        long cursor = feed.cursor();
        feed.emit("000001", "HOLD", 0.6, "b", false, null);

        @SuppressWarnings("unchecked")
        var since = (Map<String, Object>) feed.since(cursor);
        @SuppressWarnings("unchecked")
        var events = (List<Map<String, Object>>) since.get("events");
        assertEquals(1, events.size(), "只回 cursor 之后的事件");
        assertEquals("000001", events.get(0).get("code"));
        assertEquals(2L, since.get("cursor"));
    }

    @Test
    void ringBufferKeepsBounded() {
        var feed = new DiagnosisEventFeed();
        for (int i = 0; i < DiagnosisEventFeed.KEEP + 10; i++) {
            feed.emit("6005" + (10 + i % 80), "HOLD", 0.5, "x", false, null);
        }
        @SuppressWarnings("unchecked")
        var events = (List<Map<String, Object>>) feed.since(0).get("events");
        assertEquals(DiagnosisEventFeed.KEEP, events.size(), "环形缓冲不得无限增长");
    }
}
