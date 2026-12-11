package com.jujin.harness.app;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** chat 鉴权过滤器的路径边界：覆盖 /api/chat 与子路径，不误伤相邻前缀。 */
class ChatAuthFilterTest {

    @Test
    void chatPathsOnly() {
        assertTrue(ChatAuthFilter.isChatPath("/api/chat"));
        assertTrue(ChatAuthFilter.isChatPath("/api/chat/stream"));
        assertTrue(ChatAuthFilter.isChatPath("/api/chat/hitl/respond"));
        assertTrue(ChatAuthFilter.isChatPath("/%61pi/chat/stream"), "编码首段不能绕过");
        assertTrue(ChatAuthFilter.isChatPath("/api/%63hat/stream"), "编码 chat 段不能绕过");
        assertTrue(ChatAuthFilter.isChatPath("/api/program"));
        assertTrue(ChatAuthFilter.isChatPath("/api/program/notices"));
        assertTrue(ChatAuthFilter.isChatPath("/api/%70rogram/notices"), "编码 program 段不能绕过");
        assertFalse(ChatAuthFilter.isChatPath("/api/programmatic"));
        assertFalse(ChatAuthFilter.isChatPath("/api/chatty"));
        assertFalse(ChatAuthFilter.isChatPath("/api/analysis/600519"));
        assertFalse(ChatAuthFilter.isChatPath(null));
    }
}
