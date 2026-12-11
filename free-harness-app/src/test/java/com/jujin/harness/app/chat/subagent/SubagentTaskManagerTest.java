package com.jujin.harness.app.chat.subagent;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 异步子代理任务：排队/并发上限/等待/超时/取消/跨会话/中断。 */
class SubagentTaskManagerTest {

    private static SubagentRunner immediate(SubagentResult result) {
        return (prompt, sessionId, accountId) -> result;
    }

    /** 阻塞运行器：release 前占住并发槽位。 */
    private static final class Blocking implements SubagentRunner {
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger started = new AtomicInteger();

        @Override public SubagentResult run(String prompt, String sessionId, String accountId) {
            started.incrementAndGet();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
            return SubagentResult.success("ok", 1, List.of());
        }
    }

    private static void await(BooleanSupplier cond, String what) {
        long end = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < end) {
            if (cond.getAsBoolean()) return;
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        throw new AssertionError("等待超时: " + what);
    }

    /** 并发槽不保证提交顺序：等“两个 running”后返回真正处于 queued 的任务。 */
    private static SubagentTaskManager.StartResult awaitQueued(
            SubagentTaskManager manager, SubagentTaskManager.StartResult... tasks) {
        var found = new java.util.concurrent.atomic.AtomicReference<SubagentTaskManager.StartResult>();
        await(() -> {
            long running = java.util.stream.Stream.of(tasks)
                .filter(t -> "running".equals(manager.status(t.taskId(), "s1").status()))
                .count();
            if (running != 2) return false;
            for (var t : tasks) {
                if ("queued".equals(manager.status(t.taskId(), "s1").status())) {
                    found.set(t);
                    return true;
                }
            }
            return false;
        }, "出现两个 running + 一个 queued");
        return found.get();
    }

    @Test
    void startReturnsQueuedAndWaitGetsResult() {
        var manager = new SubagentTaskManager(
            immediate(SubagentResult.success("答案", 2, List.of("get_quote"))));

        var started = manager.start("查一下", "s1", "default");

        assertTrue(started.ok());
        assertNotNull(started.taskId());
        assertEquals("queued", started.status());
        var waited = manager.wait(started.taskId(), "s1", 3_000);
        assertTrue(waited.terminal());
        assertEquals("success", waited.status());
        assertEquals("答案", waited.result().answer());
        assertEquals(2, waited.result().turns());
    }

    @Test
    void concurrencyCappedAtTwoAndQueueDrains() {
        var runner = new Blocking();
        var manager = new SubagentTaskManager(runner);
        var a = manager.start("a", "s1", "default");
        var b = manager.start("b", "s1", "default");
        var c = manager.start("c", "s1", "default");
        assertTrue(a.ok() && b.ok() && c.ok());

        // 不假设 a/b 先拿槽：等“任意两个 running”，第三个必然 queued。
        await(() -> java.util.stream.Stream.of(a, b, c)
            .filter(t -> "running".equals(manager.status(t.taskId(), "s1").status()))
            .count() == 2, "两个任务进入 running");
        long runningCount = java.util.stream.Stream.of(a, b, c)
            .filter(t -> "running".equals(manager.status(t.taskId(), "s1").status()))
            .count();
        long queuedCount = java.util.stream.Stream.of(a, b, c)
            .filter(t -> "queued".equals(manager.status(t.taskId(), "s1").status()))
            .count();
        assertEquals(2, runningCount);
        assertEquals(1, queuedCount, "第 3 个任务必须排队等并发槽位");

        runner.release.countDown();
        for (var t : java.util.List.of(a, b, c)) {
            assertTrue(manager.wait(t.taskId(), "s1", 5_000).terminal(), "释放后全部完成");
        }
    }

    @Test
    void perSessionLimitIsEightActiveTasks() {
        var runner = new Blocking();
        var manager = new SubagentTaskManager(runner);
        for (int i = 0; i < SubagentTaskManager.MAX_TASKS_PER_SESSION; i++) {
            assertTrue(manager.start("t" + i, "s1", "default").ok());
        }
        var over = manager.start("over", "s1", "default");
        assertFalse(over.ok());
        assertTrue(over.error().contains("上限 8"), over.error());

        assertTrue(manager.start("other", "s2", "default").ok(), "其它会话不受影响");
        runner.release.countDown();
    }

    @Test
    void stopQueuedCancelsImmediately() {
        var runner = new Blocking();
        var manager = new SubagentTaskManager(runner);
        var a = manager.start("a", "s1", "default");
        var b = manager.start("b", "s1", "default");
        var c = manager.start("c", "s1", "default");
        var queued = awaitQueued(manager, a, b, c);

        var stopped = manager.stop(queued.taskId(), "s1");
        assertEquals("cancelled", stopped.status());
        var waited = manager.wait(queued.taskId(), "s1", 1_000);
        assertEquals("cancelled", waited.status());
        assertEquals(SubagentResult.Status.CANCELLED, waited.result().status());
        runner.release.countDown();
    }

    @Test
    void stopRunningCancelsAndIsIdempotent() {
        var runner = new Blocking();
        var manager = new SubagentTaskManager(runner);
        var started = manager.start("a", "s1", "default");
        await(() -> runner.started.get() == 1, "任务开始执行");

        var stopped = manager.stop(started.taskId(), "s1");
        assertEquals("cancelled", stopped.status());
        var again = manager.stop(started.taskId(), "s1");
        assertEquals("cancelled", again.status(), "终态幂等");
        runner.release.countDown();
    }

    @Test
    void terminalStopReturnsCurrentResult() {
        var manager = new SubagentTaskManager(
            immediate(SubagentResult.success("ok", 1, List.of())));
        var started = manager.start("a", "s1", "default");
        manager.wait(started.taskId(), "s1", 3_000);

        var stopped = manager.stop(started.taskId(), "s1");
        assertEquals("success", stopped.status(), "终态任务 stop 原样返回");
        assertEquals("ok", stopped.result().answer());
    }

    @Test
    void waitTimeoutKeepsRunningWithoutCancel() {
        var runner = new Blocking();
        var manager = new SubagentTaskManager(runner);
        var started = manager.start("a", "s1", "default");
        await(() -> runner.started.get() == 1, "任务开始执行");

        var waited = manager.wait(started.taskId(), "s1", 100);
        assertEquals("running", waited.status());
        assertNull(waited.error());
        assertNull(waited.result(), "超时不返回结果也不取消");
        assertEquals("running", manager.status(started.taskId(), "s1").status());
        runner.release.countDown();
    }

    @Test
    void waitTimeoutOnQueuedTaskReturnsQueued() {
        var runner = new Blocking();
        var manager = new SubagentTaskManager(runner);
        var a = manager.start("a", "s1", "default");
        var b = manager.start("b", "s1", "default");
        var c = manager.start("c", "s1", "default");
        var queued = awaitQueued(manager, a, b, c);

        var waited = manager.wait(queued.taskId(), "s1", 50);
        assertEquals("queued", waited.status(), "排队任务超时返回 queued（与实现一致）");
        assertNull(waited.error());
        runner.release.countDown();
    }

    @Test
    void crossSessionAndUnknownAreRejected() {
        var manager = new SubagentTaskManager(
            immediate(SubagentResult.success("ok", 1, List.of())));
        var started = manager.start("a", "s1", "default");

        var cross = manager.wait(started.taskId(), "s2", 100);
        assertTrue(cross.error().contains("不属于当前会话"));
        var unknown = manager.stop("sub_missing", "s1");
        assertTrue(unknown.error().contains("任务不存在"));
        var noSession = manager.start("a", " ", "default");
        assertFalse(noSession.ok());
    }

    @Test
    void interruptedWaitRestoresFlag() {
        var runner = new Blocking();
        var manager = new SubagentTaskManager(runner);
        var started = manager.start("a", "s1", "default");
        try {
            Thread.currentThread().interrupt();
            var waited = manager.wait(started.taskId(), "s1", 3_000);
            assertTrue(waited.error().contains("中断"), waited.error());
            assertTrue(Thread.currentThread().isInterrupted(), "必须恢复中断位");
        } finally {
            Thread.interrupted();
            runner.release.countDown();
        }
    }

    @Test
    void cancelSessionCancelsAll() {
        var runner = new Blocking();
        var manager = new SubagentTaskManager(runner);
        var a = manager.start("a", "s1", "default");
        var b = manager.start("b", "s1", "default");
        await(() -> runner.started.get() == 2, "任务开始执行");

        manager.cancelSession("s1");

        assertEquals("cancelled", manager.status(a.taskId(), "s1").status());
        assertEquals("cancelled", manager.status(b.taskId(), "s1").status());
        runner.release.countDown();
    }
}
