package com.jujin.harness.app.tui;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** TUI 审批输入/卡片解析的纯逻辑（不启动终端）。 */
class TuiApprovalTest {

    @Test
    void approvalActionMapsSingleKeysAndWords() {
        assertEquals("approve", TuiApprovalView.approvalActionOf("y"));
        assertEquals("approve", TuiApprovalView.approvalActionOf("YES"));
        assertEquals("approve", TuiApprovalView.approvalActionOf("allow"));
        assertEquals("approve-remember", TuiApprovalView.approvalActionOf("a"));
        assertEquals("approve-remember", TuiApprovalView.approvalActionOf("always"));
        assertEquals("reject", TuiApprovalView.approvalActionOf("n"));
        assertEquals("reject", TuiApprovalView.approvalActionOf("deny"));
        assertEquals("skip", TuiApprovalView.approvalActionOf("s"));
        assertEquals("edit", TuiApprovalView.approvalActionOf("e"));
        assertEquals("edit", TuiApprovalView.approvalActionOf("edit"));
        assertEquals("view", TuiApprovalView.approvalActionOf("v"));
        assertEquals("quit", TuiApprovalView.approvalActionOf("q"));
        assertNull(TuiApprovalView.approvalActionOf(""));
        assertNull(TuiApprovalView.approvalActionOf("maybe"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void approvalCardsPreferNewProtocol() {
        var resp = Map.<String, Object>of(
            "type", "APPROVAL_REQUEST",
            "sessionId", "s1",
            "cards", List.of(
                Map.of("callId", "c1", "toolName", "w1", "title", "写一",
                    "summary", "a=1", "argsJson", "{}", "reason", "r", "alwaysAsk", true),
                Map.of("callId", "c2", "toolName", "w2", "title", "写二",
                    "summary", "b=2", "argsJson", "{}", "reason", "r", "alwaysAsk", false)));
        var cards = TuiApprovalView.approvalCards(resp);
        assertEquals(2, cards.size());
        assertEquals("c1", TuiApprovalView.callOf(cards.get(0)));
        assertTrue(TuiApprovalView.alwaysAsk(cards.get(0)));
        assertFalse(TuiApprovalView.alwaysAsk(cards.get(1)));
    }

    @Test
    void approvalCardsFallBackToLegacySingleCard() {
        var resp = Map.<String, Object>of(
            "type", "APPROVAL_REQUEST",
            "sessionId", "s1",
            "toolCallId", "c1",
            "toolName", "memory_write",
            "toolArgsJson", "{\"k\":\"v\"}");
        var cards = TuiApprovalView.approvalCards(resp);
        assertEquals(1, cards.size());
        assertEquals("c1", TuiApprovalView.callOf(cards.get(0)));
        assertEquals("memory_write", TuiApprovalView.toolOf(cards.get(0)));
        assertFalse(TuiApprovalView.alwaysAsk(cards.get(0)));
    }

    @Test
    void emptyResponseYieldsNoCards() {
        assertTrue(TuiApprovalView.approvalCards(Map.of("type", "APPROVAL_REQUEST")).isEmpty());
    }
}
