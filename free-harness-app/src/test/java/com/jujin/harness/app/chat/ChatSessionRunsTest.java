package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 会话运行准入：同一会话单飞、取消幂等、释放后可重新占位。 */
class ChatSessionRunsTest {

    @Test
    void sameSessionAllowsOnlyOneRun() {
        var runs = new ChatSessionRuns();
        var run = runs.tryAcquire("s1");
        assertNotNull(run);
        assertNull(runs.tryAcquire("s1"), "同一会话第二条运行必须被拒");
        assertNotNull(runs.tryAcquire("s2"), "不同会话互不影响");

        var status = runs.status("s1");
        assertTrue(status.busy());
        assertEquals(run.runId(), status.activeRunId());
        assertFalse(status.cancelRequested());

        run.close();
        assertFalse(runs.status("s1").busy());
        assertNotNull(runs.tryAcquire("s1"), "释放后可以重新受理");
    }

    @Test
    void cancelIsIdempotentAndVisibleInStatus() {
        var runs = new ChatSessionRuns();
        var run = runs.tryAcquire("s1");
        assertTrue(runs.cancel("s1"));
        assertFalse(runs.cancel("s1"), "重复停止返回 false");
        assertTrue(runs.status("s1").cancelRequested());
        assertNull(runs.tryAcquire("s1"), "取消后、释放前仍占用会话");

        run.close();
        assertFalse(runs.cancel("s1"), "无运行时可停止返回 false");
    }

    @Test
    void unknownSessionIsIdle() {
        var runs = new ChatSessionRuns();
        assertFalse(runs.status("missing").busy());
        assertNull(runs.active("missing"));
        assertFalse(runs.cancel("missing"));
    }
}
