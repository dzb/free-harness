package com.jujin.harness.app.chat.subagent;

import com.jujin.harness.app.chat.program.ProgramInboxStore;
import com.jujin.harness.app.chat.program.ProgramNotice;
import com.jujin.harness.app.chat.program.ProgramNoticeSink;
import com.jujin.harness.app.chat.program.ProgramSource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 子代理终态通知：状态映射、单次 emit、sink 异常隔离、端到端。 */
class SubagentNoticeTest {

    private static final class Recording implements ProgramNoticeSink {
        final List<ProgramNotice> notices = new CopyOnWriteArrayList<>();
        @Override public void emit(ProgramNotice notice) { notices.add(notice); }
    }

    /** 通知在锁外异步 emit：终态返回后短暂轮询。 */
    private static void awaitCount(Recording sink, int count) {
        long end = System.currentTimeMillis() + 2_000;
        while (System.currentTimeMillis() < end && sink.notices.size() < count) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        assertEquals(count, sink.notices.size());
    }

    private static SubagentTaskManager manager(SubagentRunner runner, Recording sink) {
        return new SubagentTaskManager(runner, sink);
    }

    @Test
    void successMapsToNoticeWithAnswerAndUsage() {
        var sink = new Recording();
        var mgr = manager((p, s, a) ->
            SubagentResult.success("结论", 2, List.of("get_quote", "web_search")), sink);

        var started = mgr.start("查一下", "s1", "default");
        mgr.wait(started.taskId(), "s1", 3_000);

        awaitCount(sink, 1);
        var n = sink.notices.get(0);
        assertEquals(ProgramSource.SUBAGENT, n.source());
        assertEquals("pn-" + started.taskId(), n.id());
        assertEquals(started.taskId(), n.taskId());
        assertEquals(ProgramNotice.Status.SUCCESS, n.status());
        assertEquals("子代理任务完成", n.title());
        assertTrue(n.summary().contains("结论"), n.summary());
        assertTrue(n.summary().contains("turns=2"), n.summary());
        assertTrue(n.summary().contains("get_quote,web_search"), n.summary());
        assertTrue(n.unread());
    }

    @Test
    void failureAndTimeoutAndCancelMapToNoticeStatus() {
        var sink = new Recording();
        var failMgr = manager((p, s, a) -> SubagentResult.failure("数据源不可用"), sink);
        failMgr.wait(failMgr.start("x", "s1", "default").taskId(), "s1", 3_000);
        awaitCount(sink, 1);
        assertEquals(ProgramNotice.Status.FAILED, sink.notices.get(0).status());
        assertTrue(sink.notices.get(0).summary().contains("数据源不可用"));

        var timeoutMgr = manager((p, s, a) -> SubagentResult.timeout("超时"), sink);
        timeoutMgr.wait(timeoutMgr.start("x", "s1", "default").taskId(), "s1", 3_000);
        awaitCount(sink, 2);
        var timeout = sink.notices.get(1);
        assertEquals(ProgramNotice.Status.FAILED, timeout.status());
        assertEquals("子代理任务超时", timeout.title());

        var blocked = new CountDownLatch(1);
        var cancelMgr = manager((p, s, a) -> {
            try {
                blocked.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return SubagentResult.success("late", 1, List.of());
        }, sink);
        var task = cancelMgr.start("slow", "s1", "default");
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        cancelMgr.stop(task.taskId(), "s1");
        blocked.countDown();
        awaitCount(sink, 3);

        var cancelled = sink.notices.get(2);
        assertEquals(ProgramNotice.Status.CANCELLED, cancelled.status());
        assertEquals("子代理任务已取消", cancelled.title());
    }

    @Test
    void emitsExactlyOnceEvenWithRepeatedStop() {
        var sink = new Recording();
        var block = new CountDownLatch(1);
        var mgr = manager((p, s, a) -> {
            try {
                block.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return SubagentResult.success("late", 1, List.of());
        }, sink);
        var task = mgr.start("x", "s1", "default");
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        mgr.stop(task.taskId(), "s1");
        mgr.stop(task.taskId(), "s1");
        mgr.wait(task.taskId(), "s1", 1_000);
        block.countDown();
        awaitCount(sink, 1);
        try {
            Thread.sleep(100);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        assertEquals(1, sink.notices.size(), "终态只能 emit 一次");
    }

    @Test
    void sinkFailureDoesNotAffectTaskOrWait() {
        var sink = new ProgramNoticeSink() {
            @Override public void emit(ProgramNotice notice) {
                throw new IllegalStateException("sink boom");
            }
        };
        var mgr = new SubagentTaskManager((p, s, a) ->
            SubagentResult.success("ok", 1, List.of()), sink);

        var started = mgr.start("x", "s1", "default");
        var waited = mgr.wait(started.taskId(), "s1", 3_000);

        assertTrue(waited.terminal());
        assertEquals("success", waited.status());
        assertEquals("ok", waited.result().answer());
    }

    @Test
    void crossSessionWaitDoesNotEmitAnExtraNotice() {
        var sink = new Recording();
        var mgr = manager((p, s, a) -> SubagentResult.success("ok", 1, List.of()), sink);
        var started = mgr.start("x", "s1", "default");

        var cross = mgr.wait(started.taskId(), "s2", 100);
        assertFalse(cross.error() == null);

        mgr.wait(started.taskId(), "s1", 3_000);
        awaitCount(sink, 1);
        assertEquals("s1", sink.notices.get(0).sessionId());
    }

    @Test
    void storeEndToEndRecordsUnreadNotice() {
        var store = new ProgramInboxStore(false);
        var mgr = new SubagentTaskManager((p, s, a) ->
            SubagentResult.success("结论", 1, List.of()), store);

        var started = mgr.start("查一下", "s1", "default");
        mgr.wait(started.taskId(), "s1", 3_000);

        long end = System.currentTimeMillis() + 2_000;
        while (System.currentTimeMillis() < end && store.unread("s1") == 0) {
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        var list = store.list("s1", false);
        assertEquals(1, list.size());
        assertEquals(ProgramSource.SUBAGENT, list.get(0).source());
        assertEquals("pn-" + started.taskId(), list.get(0).id());
        assertEquals(1, store.unread("s1"));
    }
}
