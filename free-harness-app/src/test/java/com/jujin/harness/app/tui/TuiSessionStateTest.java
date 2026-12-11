package com.jujin.harness.app.tui;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** TUI 会话状态：默认值、覆盖、集合活引用与计数增减。 */
class TuiSessionStateTest {

    @Test
    void defaults() {
        var s = new TuiSessionState();
        assertEquals("", s.activeSessionId());
        assertEquals("default", s.activeAccountId());
        assertTrue(s.pendingAttachments().isEmpty());
        assertNull(s.pendingCallId());
        assertNull(s.pendingSessionId());
        assertFalse(s.decisionStreamRendered());
        assertFalse(s.traceExpanded());
        assertEquals(0, s.toolCount());
        assertTrue(s.lastToolTrace().isEmpty());
        assertEquals(0, s.turnToolCount());
        assertTrue(s.turnToolCounts().isEmpty());
        assertEquals(0, s.deferredToolCount());
        assertTrue(s.deferredToolCounts().isEmpty());
        assertNull(s.statusSnapshot());
        assertEquals(0L, s.statusFetchedAt());
        assertNull(s.statusSession());
        assertNull(s.statusAccount());
        assertFalse(s.statusPollerRunning());
        assertNull(s.statusPoller());
        assertEquals(0L, s.diagnosisEventCursor());
    }

    @Test
    void settersOverride() {
        var s = new TuiSessionState();
        s.setActiveSessionId("sess-1");
        s.setActiveAccountId("acc-1");
        s.setPendingCallId("call-1");
        s.setPendingSessionId("sess-1");
        s.setDecisionStreamRendered(true);
        s.setTraceExpanded(true);
        s.setToolCount(7);
        s.setTurnToolCount(3);
        s.setDeferredToolCount(2);
        s.setStatusFetchedAt(123L);
        s.setStatusSession("sess-1");
        s.setStatusAccount("acc-1");
        s.setStatusPollerRunning(true);
        s.setDiagnosisEventCursor(99L);
        var poller = Thread.ofVirtual().unstarted(() -> { });
        s.setStatusPoller(poller);

        assertEquals("sess-1", s.activeSessionId());
        assertEquals("acc-1", s.activeAccountId());
        assertEquals("call-1", s.pendingCallId());
        assertEquals("sess-1", s.pendingSessionId());
        assertTrue(s.decisionStreamRendered());
        assertTrue(s.traceExpanded());
        assertEquals(7, s.toolCount());
        assertEquals(3, s.turnToolCount());
        assertEquals(2, s.deferredToolCount());
        assertEquals(123L, s.statusFetchedAt());
        assertEquals("sess-1", s.statusSession());
        assertEquals("acc-1", s.statusAccount());
        assertTrue(s.statusPollerRunning());
        assertSame(poller, s.statusPoller());
        assertEquals(99L, s.diagnosisEventCursor());
    }

    @Test
    void collectionsAreLiveReferences() {
        var s = new TuiSessionState();
        var trace = s.lastToolTrace();
        trace.add("get_quote");
        trace.add("get_indicator");
        assertEquals(2, s.lastToolTrace().size());
        trace.remove(0);
        assertEquals(1, s.lastToolTrace().size());

        s.turnToolCounts().merge("get_quote", 1, Integer::sum);
        s.turnToolCounts().merge("get_quote", 1, Integer::sum);
        assertEquals(2, s.turnToolCounts().get("get_quote"));
        s.deferredToolCounts().putAll(s.turnToolCounts());
        assertEquals(1, s.deferredToolCounts().size());
        s.turnToolCounts().clear();
        assertTrue(s.turnToolCounts().isEmpty());
        assertEquals(1, s.deferredToolCounts().size(), "putAll 是拷贝");

        s.pendingAttachments().add(Map.of("id", "a-1", "name", "a.txt"));
        assertEquals(1, s.pendingAttachments().size());
        s.pendingAttachments().clear();
        assertTrue(s.pendingAttachments().isEmpty());
    }

    @Test
    void countersAccumulate() {
        var s = new TuiSessionState();
        s.addToolCount(3);
        s.addToolCount(4);
        assertEquals(7, s.toolCount());
        s.setToolCount(0);
        assertEquals(0, s.toolCount());

        s.addTurnToolCount(1);
        s.addTurnToolCount(2);
        assertEquals(3, s.turnToolCount());
    }
}
