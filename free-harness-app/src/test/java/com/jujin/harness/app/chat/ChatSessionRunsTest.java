package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import java.util.List;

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
    void steerDrainsInOrderAndIsBounded() {
        var runs = new ChatSessionRuns();
        var run = runs.tryAcquire("s1");
        run.markSteerable();
        assertTrue(run.steer(" 先看风险 "));
        assertTrue(run.steer("再看估值"));
        assertEquals(2, run.pendingSteers());
        assertEquals(List.of("先看风险", "再看估值"), run.drainSteers(), "旧→新，且剥掉首尾空白");
        assertTrue(run.drainSteers().isEmpty(), "取走后邮箱为空");
        assertFalse(run.steer("   "), "空白插话不入队");
        assertFalse(run.steer("x".repeat(ChatSessionRuns.MAX_STEER_CHARS + 1)),
            "超长插话不入队");

        for (int i = 0; i < ChatSessionRuns.MAX_STEERS; i++) assertTrue(run.steer("s" + i));
        assertFalse(run.steer("overflow"), "超过上限拒绝");
        run.close();
    }

    @Test
    void cancelAndCloseClearSteerMailbox() {
        var runs = new ChatSessionRuns();
        var run = runs.tryAcquire("s1");
        run.markSteerable();
        assertTrue(run.steer("a"));
        assertTrue(runs.cancel("s1"));
        assertEquals(0, run.pendingSteers(), "停止时清空插话");
        assertFalse(run.steer("b"), "已停止的 run 不再收插话");
        run.close();
        assertFalse(run.steer("c"), "关闭后的 run 不再收插话");
    }

    @Test
    void nonSteerableRunRejectsWithoutMailbox() {
        var runs = new ChatSessionRuns();
        var run = runs.tryAcquire("s1");
        assertFalse(run.steer("a"), "尚未进入 AgentRunner 路径时不收插话");
        assertEquals(0, run.pendingSteers());
        run.markSteerable();
        assertTrue(run.steer("a"));
        run.close();
    }

    @Test
    void ifIdleIsAtomicWithAcquire() {
        var runs = new ChatSessionRuns();
        var run = runs.tryAcquire("s1");
        assertNotNull(run);
        assertFalse(runs.ifIdle("s1", () -> fail("忙时不得执行恢复动作")),
            "运行中 ifIdle 返回 false");
        run.close();
        var executed = new java.util.concurrent.atomic.AtomicBoolean();
        assertTrue(runs.ifIdle("s1", () -> executed.set(true)));
        assertTrue(executed.get());
        assertNotNull(runs.tryAcquire("s1"), "ifIdle 结束后可正常占位");
    }

    @Test
    void unknownSessionIsIdle() {
        var runs = new ChatSessionRuns();
        assertFalse(runs.status("missing").busy());
        assertNull(runs.active("missing"));
        assertFalse(runs.cancel("missing"));
    }
}
