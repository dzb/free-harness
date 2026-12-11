package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 运行控制：单飞、停止、插话、排队、清除与 ThreadLocal 当前 run。 */
class ChatRunCoordinatorTest {

    private static ChatRunCoordinator.QueuedMessage msg(String sessionId, String text) {
        return new ChatRunCoordinator.QueuedMessage(null, sessionId, "u1", "default",
            text, List.of(), 0L);
    }

    @Test
    void admissionIsSingleFlight() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");
        assertNotNull(run);
        assertSame(run, c.active("s1"));
        assertNull(c.tryAcquire("s1"), "同一会话只能有一个运行");
        run.close();
        assertNull(c.active("s1"));
        var next = c.tryAcquire("s1");
        assertNotNull(next, "释放后可再次占住");
        next.close();
    }

    @Test
    void statusReflectsRunState() {
        var c = new ChatRunCoordinator();
        assertFalse(c.status("s1").busy());
        var run = c.tryAcquire("s1");
        var status = c.status("s1");
        assertTrue(status.busy());
        assertEquals(run.runId(), status.activeRunId());
        assertEquals(0, status.pendingSteers());
        assertFalse(status.cancelRequested());

        run.markSteerable();
        assertTrue(c.steer("s1", "补充").steered());
        assertEquals(1, c.status("s1").pendingSteers());

        assertTrue(c.stop("s1"));
        assertTrue(c.status("s1").cancelRequested());
        assertFalse(c.stop("s1"), "重复停止返回 false");
        run.close();
        assertFalse(c.status("s1").busy());
    }

    @Test
    void stopCancelsRunningAndQueued() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");
        assertTrue(c.enqueue(msg("s1", "排队消息")).queued());

        assertTrue(c.stop("s1"));
        assertTrue(run.cancelled(), "运行被取消");
        assertEquals("cancelled", c.queueStatus("s1").state(), "排队转为取消");
        assertFalse(c.stop("s1"), "都已取消后返回 false");
        run.close();
    }

    @Test
    void steerValidatesTextAndRunState() {
        var c = new ChatRunCoordinator();
        assertEquals("missing_session", c.steer(null, "x").reason());
        assertEquals("empty_message", c.steer("s1", "  ").reason());
        assertEquals("message_too_long",
            c.steer("s1", "x".repeat(ChatSessionRuns.MAX_STEER_CHARS + 1)).reason());
        assertEquals("no_active_run", c.steer("s1", "x").reason());

        var run = c.tryAcquire("s1");
        assertEquals("not_steerable", c.steer("s1", "x").reason(),
            "未进入工具循环前不接受插话");

        run.markSteerable();
        var ok = c.steer("s1", "  补充  ");
        assertTrue(ok.steered());
        assertEquals(1, ok.queuedSteers());

        for (int i = 1; i < ChatSessionRuns.MAX_STEERS; i++) {
            assertTrue(c.steer("s1", "s" + i).steered());
        }
        var full = c.steer("s1", "溢出");
        assertFalse(full.steered());
        assertEquals("steer_queue_full", full.reason());
        run.close();
    }

    @Test
    void enqueueValidatesAndRequiresActiveRun() {
        var c = new ChatRunCoordinator();
        assertEquals("empty_message", c.enqueue(msg("s1", " ")).reason());
        assertEquals("message_too_long",
            c.enqueue(msg("s1", "x".repeat(2001))).reason());
        assertEquals("no_active_run", c.enqueue(msg("s1", "hello")).reason());
        assertEquals("no_active_run", c.enqueue(msg(" ", "hello")).reason());

        var run = c.tryAcquire("s1");
        var first = c.enqueue(msg("s1", "第一条"));
        assertTrue(first.queued());
        assertNotNull(first.queueId());
        var second = c.enqueue(msg("s1", "第二条"));
        assertFalse(second.queued());
        assertEquals("queue_full", second.reason(), "单会话只允许一条待执行");

        var claimed = c.claimQueued("s1");
        assertNotNull(claimed);
        assertEquals(first.queueId(), claimed.queueId());
        assertEquals("第一条", claimed.message());
        assertEquals("u1", claimed.userId());
        assertEquals("default", claimed.accountId());
        assertNull(c.claimQueued("s1"), "已在 RUNNING，不重复取");
        run.close();
    }

    @Test
    void enqueueFillsDefaultUserAndAccount() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s2");
        var result = c.enqueue(new ChatRunCoordinator.QueuedMessage(null, "s2", null, " ",
            "hi", null, 0L));
        assertTrue(result.queued());
        var claimed = c.claimQueued("s2");
        assertEquals(ChatAgent.DEFAULT_USER_ID, claimed.userId());
        assertEquals(ChatSessionStore.DEFAULT_ACCOUNT, claimed.accountId());
        assertEquals(List.of(), claimed.attachmentIds());
        run.close();
    }

    @Test
    void claimCompleteFailAndCancel() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");
        var queued = c.enqueue(msg("s1", "任务"));
        var claimed = c.claimQueued("s1");
        assertFalse(c.queueCancelled(claimed.queueId()));

        c.completeQueued(claimed.queueId());
        assertEquals("done", c.queueStatus("s1").state());

        assertFalse(c.cancelQueued("s1"), "终态（DONE）不接受取消");
        assertTrue(c.clearQueue("s1"));
        assertNull(c.queueStatus("s1"), "终态被清理");

        assertTrue(c.enqueue(msg("s1", "失败任务")).queued());
        var second = c.claimQueued("s1");
        c.failQueued(second.queueId(), "boom");
        assertEquals("failed", c.queueStatus("s1").state());
        assertEquals("boom", c.queueStatus("s1").error());

        assertTrue(c.enqueue(msg("s1", "取消任务")).queued());
        var third = c.claimQueued("s1");
        assertTrue(c.cancelQueued("s1"));
        assertTrue(c.queueCancelled(third.queueId()));
        assertEquals("cancelled", c.queueStatus("s1").state());
        run.close();
    }

    @Test
    void clearRunningQueueCancelsRun() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");
        c.enqueue(msg("s1", "执行中"));
        c.claimQueued("s1");

        assertTrue(c.clearQueue("s1"));
        assertTrue(run.cancelled(), "RUNNING 分支必须停止当前 run");
        assertEquals("cancelled", c.queueStatus("s1").state());
        assertFalse(c.clearQueue("missing"), "无队列返回 false");
        run.close();
    }

    @Test
    void clearSessionQueueDropsEntry() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");
        c.enqueue(msg("s1", "待删除"));
        c.clearSessionQueue("s1");
        assertNull(c.queueStatus("s1"), "清空会话时条目直接移除");
        run.close();
    }

    @Test
    void currentRunIsThreadLocal() throws Exception {
        var c = new ChatRunCoordinator();
        assertNull(c.current());
        var run = c.tryAcquire("s1");
        c.setCurrent(run);
        assertSame(run, c.current());

        var other = new AtomicReference<ChatSessionRuns.ActiveRun>();
        Thread.ofVirtual().start(() -> other.set(c.current())).join();
        assertNull(other.get(), "其它线程看不到本线程的当前 run");

        assertSame(run, c.active("s1"));
        c.clearCurrent();
        assertNull(c.current());
        run.close();
    }

    @Test
    void drainSteersOnlyFromCurrentThreadRun() {
        var c = new ChatRunCoordinator();
        var run = c.tryAcquire("s1");
        run.markSteerable();
        assertTrue(c.steer("s1", "一").steered());
        assertTrue(c.steer("s1", "二").steered());
        assertEquals(List.of(), c.drainSteers(), "未绑定当前线程时取不到");

        c.setCurrent(run);
        try {
            assertEquals(List.of("一", "二"), c.drainSteers());
            assertEquals(List.of(), c.drainSteers(), "取走后邮箱清空");
            assertEquals(0, c.status("s1").pendingSteers());
        } finally {
            c.clearCurrent();
            run.close();
        }
    }

    @Test
    void newQueueIdHasQueuePrefix() {
        var c = new ChatRunCoordinator();
        assertTrue(c.newQueueId().startsWith("q-"));
    }
}
