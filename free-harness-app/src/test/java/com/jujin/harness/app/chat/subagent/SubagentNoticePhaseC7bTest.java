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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * C7b 补充契约（SubagentNoticeTest 之外）：
 * 排队取消也要发通知、cancelSession 只发未终态、sink 阻塞不拖住 wait、
 * 跨会话隔离、timeout 标题/摘要、ProgramInboxStore.emit 端到端合并。
 */
class SubagentNoticePhaseC7bTest {

    private static final class Recording implements ProgramNoticeSink {
        final List<ProgramNotice> notices = new CopyOnWriteArrayList<>();
        @Override public void emit(ProgramNotice notice) { notices.add(notice); }
    }

    private static final class Blocking implements SubagentRunner {
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger started = new AtomicInteger();
        final List<String> prompts = java.util.Collections.synchronizedList(new java.util.ArrayList<>());

        @Override public SubagentResult run(String prompt, String sessionId, String accountId) {
            started.incrementAndGet();
            prompts.add(prompt);
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return SubagentResult.cancelled("中断");
            }
            return SubagentResult.success("done:" + prompt, 1, List.of("get_quote"));
        }
    }

    private static void await(BooleanSupplier cond, String what) {
        long end = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < end) {
            if (cond.getAsBoolean()) return;
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("等待被中断: " + what);
            }
        }
        fail("等待超时: " + what);
    }

    private static String awaitQueued(SubagentTaskManager m, String sid, String... ids) {
        final String[] found = new String[1];
        await(() -> {
            for (String id : ids) {
                if ("queued".equals(m.status(id, sid).status())) {
                    found[0] = id;
                    return true;
                }
            }
            return false;
        }, "出现排队任务");
        return found[0];
    }

    @Test
    void queueCancelEmitsCancelledWithoutRunning() {
        var sink = new Recording();
        var runner = new Blocking();
        var mgr = new SubagentTaskManager(runner, sink);
        var a = mgr.start("pa", "s1", "default");
        var b = mgr.start("pb", "s1", "default");
        var c = mgr.start("pc", "s1", "default");
        await(() -> runner.started.get() == 2, "两个执行中");
        String queued = awaitQueued(mgr, "s1", a.taskId(), b.taskId(), c.taskId());
        String queuedPrompt = queued.equals(a.taskId()) ? "pa"
            : queued.equals(b.taskId()) ? "pb" : "pc";

        var stopped = mgr.stop(queued, "s1");
        assertEquals("cancelled", stopped.status());
        await(() -> sink.notices.size() == 1, "排队取消通知");

        var notice = sink.notices.get(0);
        assertEquals(ProgramNotice.Status.CANCELLED, notice.status());
        assertEquals("子代理任务已取消", notice.title());
        assertEquals("pn-" + queued, notice.id());
        assertEquals(queued, notice.taskId());
        assertEquals("s1", notice.sessionId());
        assertEquals(ProgramSource.SUBAGENT, notice.source());
        assertFalse(runner.prompts.contains(queuedPrompt), "取消的排队任务不得执行");
        runner.release.countDown();
    }

    @Test
    void cancelSessionEmitsOnlyForNonTerminal() {
        var sink = new Recording();
        var runner = new Blocking();
        var mgr = new SubagentTaskManager(runner, sink);
        var a = mgr.start("pa", "s1", "default");
        var b = mgr.start("pb", "s1", "default");
        var c = mgr.start("pc", "s1", "default");
        var other = mgr.start("px", "s2", "default");
        await(() -> runner.started.get() == 3, "三个执行中");

        // 先手工取消一个（terminal），cancelSession 不得重复发它
        mgr.stop(a.taskId(), "s1");
        await(() -> sink.notices.size() == 1, "手工取消通知");
        mgr.cancelSession("s1");

        await(() -> sink.notices.stream().filter(n -> n.sessionId().equals("s1")).count() == 3,
            "s1 共三条取消通知");
        var ids = sink.notices.stream().filter(n -> n.sessionId().equals("s1"))
            .map(ProgramNotice::taskId).toList();
        assertEquals(3, ids.stream().distinct().count(), "terminal 任务不得重复 emit: " + ids);
        assertEquals(1, ids.stream().filter(id -> id.equals(a.taskId())).count());
        assertEquals("running", mgr.status(other.taskId(), "s2").status(), "不得误伤其它会话");
        assertEquals(0, sink.notices.stream().filter(n -> n.sessionId().equals("s2")).count());
        runner.release.countDown();
    }

    @Test
    void blockingSinkDoesNotBlockTaskWait() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var sink = new ProgramNoticeSink() {
            @Override public void emit(ProgramNotice notice) {
                entered.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        var mgr = new SubagentTaskManager((p, s, a) ->
            SubagentResult.success("ok", 1, List.of()), sink);

        var started = mgr.start("x", "s1", "default");
        long began = System.currentTimeMillis();
        var waited = mgr.wait(started.taskId(), "s1", 3_000);
        long elapsed = System.currentTimeMillis() - began;

        assertTrue(waited.terminal());
        assertEquals("success", waited.status());
        assertTrue(elapsed < 1_500, "sink 阻塞不得拖住 task_wait，实际 " + elapsed + "ms");
        assertTrue(entered.await(2, TimeUnit.SECONDS), "通知应最终发出");
        release.countDown();
    }

    @Test
    void sinkFailureOnCancelKeepsTerminalState() {
        var sink = new ProgramNoticeSink() {
            @Override public void emit(ProgramNotice notice) {
                throw new IllegalStateException("sink boom");
            }
        };
        var mgr = new SubagentTaskManager((p, s, a) ->
            SubagentResult.success("ok", 1, List.of()), sink);
        var started = mgr.start("x", "s1", "default");
        mgr.wait(started.taskId(), "s1", 3_000);

        var again = mgr.stop(started.taskId(), "s1");
        assertEquals("success", again.status(), "sink 异常不得影响终态");
        assertEquals("ok", again.result().answer());
        assertEquals(0, mgr.activeCount("s1"));
    }

    @Test
    void timeoutAndCrossSessionFields() {
        var sink = new Recording();
        var mgr = new SubagentTaskManager((p, s, a) ->
            SubagentResult.timeout("太慢了"), sink);
        var s1 = mgr.start("x", "s1", "default");
        var s2 = mgr.start("y", "s2", "default");
        mgr.wait(s1.taskId(), "s1", 3_000);
        mgr.wait(s2.taskId(), "s2", 3_000);
        await(() -> sink.notices.size() == 2, "两条通知");

        for (var n : sink.notices) {
            assertEquals(ProgramNotice.Status.FAILED, n.status());
            assertEquals("子代理任务超时", n.title());
            assertTrue(n.summary().contains("太慢了"), n.summary());
            assertEquals(0L, n.readAt());
            assertTrue(n.createdAt() > 0);
        }
        // 两个任务并发完成：不假设通知顺序，只校验会话归属与 id 唯一。
        assertEquals(java.util.Set.of("s1", "s2"),
            sink.notices.stream().map(ProgramNotice::sessionId)
                .collect(java.util.stream.Collectors.toSet()));
        assertNotEquals(sink.notices.get(0).id(), sink.notices.get(1).id());
    }

    @Test
    void storeEmitEndToEndMergesAndPreservesRead() {
        var store = new ProgramInboxStore();
        var mgr = new SubagentTaskManager((p, s, a) ->
            SubagentResult.success("结论", 1, List.of()), store);
        var started = mgr.start("x", "s1", "default");
        mgr.wait(started.taskId(), "s1", 3_000);
        await(() -> store.unread("s1") == 1, "store 写入通知");

        var notice = store.list("s1", false).get(0);
        assertTrue(store.markRead("s1", notice.id()));
        // emit 同一通知：store 合并，保留已读
        store.emit(notice);
        assertEquals(1, store.list("s1", false).size());
        assertFalse(store.list("s1", false).get(0).unread());

        // 非法通知（sessionId 不匹配）时 emit 只 WARN，不抛
        var invalid = new ProgramNotice("pn-bad", "bad/id", ProgramSource.SUBAGENT, "t",
            ProgramNotice.Status.SUCCESS, "t", "s", 1L, 0L);
        assertDoesNotThrow(() -> store.emit(invalid));
    }
}
