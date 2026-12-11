package com.jujin.harness.app.chat.program;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link SessionProgramScheduler} 的契约补充测试：边界到期、平局排序、执行内重入、
 * 执行中替换、空 message 异常回退、null 容错、ProgramTask 校验与 metadata 只读、
 * 并发 tick 不同任务恰好一次、跨会话同 taskId 隔离、Error 映射、中断/取消停止本批。
 *
 * <p>与开发者的 {@code SessionProgramSchedulerTest} 互补，不重复其已覆盖场景。
 */
class ProgramSchedulerContractTest {

    private static ProgramTask task(String taskId, String sessionId, long runAt) {
        return task(taskId, sessionId, runAt, "扫描自选股");
    }

    private static ProgramTask task(String taskId, String sessionId, long runAt, String prompt) {
        return new ProgramTask(taskId, sessionId, ProgramSource.LOOP, prompt, runAt, Map.of());
    }

    private static List<String> ids(List<ProgramTask> tasks) {
        return tasks.stream().map(ProgramTask::taskId).toList();
    }

    private static List<String> runIds(List<ProgramScheduler.ProgramRun> runs) {
        return runs.stream().map(run -> run.task().taskId()).toList();
    }

    private static ProgramScheduler.ProgramRun runFor(
        List<ProgramScheduler.ProgramRun> runs, String taskId) {
        return runs.stream()
            .filter(run -> run.task().taskId().equals(taskId))
            .findFirst()
            .orElseThrow(() -> new AssertionError("缺少任务结果: " + taskId));
    }

    @Test
    void taskDueAtNowRunsAndFutureStaysPending() {
        List<String> executed = new CopyOnWriteArrayList<>();
        var scheduler = new SessionProgramScheduler(task -> {
            executed.add(task.taskId());
            return ProgramResult.success("ok");
        });
        scheduler.schedule(task("due", "s1", 1_000));
        scheduler.schedule(task("future", "s1", 1_001));

        var runs = scheduler.tick(1_000);

        assertEquals(List.of("due"), runIds(runs), "runAt == now 必须到期");
        assertEquals(List.of("due"), executed);
        assertEquals(List.of("future"), ids(scheduler.pending("s1")), "未来任务不得执行");
        assertTrue(scheduler.tick(1_000).isEmpty(), "已执行任务不会再次到期");
        assertEquals(1, executed.size());
    }

    @Test
    void equalRunAtOrdersByTaskIdAndMatchesPending() {
        var scheduler = new SessionProgramScheduler(task -> ProgramResult.success("ok"));
        scheduler.schedule(task("zeta", "s1", 100));
        scheduler.schedule(task("alpha", "s1", 100));
        scheduler.schedule(task("mike", "s1", 100));

        List<String> pending = ids(scheduler.pending("s1"));
        assertEquals(List.of("alpha", "mike", "zeta"), pending, "同 runAt 按 taskId 稳定排序");

        var runs = scheduler.tick(100);
        assertEquals(pending, runIds(runs), "tick 执行顺序必须与 pending 一致");
    }

    @Test
    void tickCalledFromExecutorDoesNotRerunSameTask() {
        AtomicInteger executions = new AtomicInteger();
        AtomicReference<List<ProgramScheduler.ProgramRun>> nestedRuns = new AtomicReference<>();
        AtomicReference<SessionProgramScheduler> holder = new AtomicReference<>();
        var scheduler = new SessionProgramScheduler(task -> {
            executions.incrementAndGet();
            nestedRuns.set(holder.get().tick(100));
            return ProgramResult.success("ok");
        });
        holder.set(scheduler);
        scheduler.schedule(task("job", "s1", 0));

        var runs = scheduler.tick(100);

        assertEquals(1, runs.size());
        assertEquals(1, executions.get(), "执行器内重入 tick 不得再次执行同一任务");
        assertNotNull(nestedRuns.get());
        assertTrue(nestedRuns.get().isEmpty(), "重入 tick 应看到任务已被认领/移除");
        assertTrue(scheduler.pending("s1").isEmpty());
    }

    @Test
    void replacementDuringExecutionKeepsNewTaskPending() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> executed = new CopyOnWriteArrayList<>();
        var scheduler = new SessionProgramScheduler(task -> {
            executed.add(task.prompt());
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("release 等待超时");
            }
            return ProgramResult.success("result-" + task.prompt());
        });
        scheduler.schedule(task("job", "s1", 100, "old"));

        AtomicReference<List<ProgramScheduler.ProgramRun>> runsRef = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread tickThread = Thread.ofVirtual().start(() -> {
            try {
                runsRef.set(scheduler.tick(100));
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        });
        assertTrue(entered.await(5, TimeUnit.SECONDS), "执行器应已开始执行旧任务");

        // 执行中同 (sessionId, taskId) 替换：新条目必须幸存到 pending，旧任务结果照常返回。
        scheduler.schedule(task("job", "s1", 200, "new"));
        release.countDown();
        tickThread.join(5_000);

        assertFalse(tickThread.isAlive());
        assertNull(failure.get(), () -> "tick 线程异常: " + failure.get());
        if (failure.get() != null) return;

        List<ProgramScheduler.ProgramRun> runs = runsRef.get();
        assertEquals(1, runs.size());
        assertEquals("old", runs.get(0).task().prompt(), "旧任务结果必须照常返回");
        assertEquals("result-old", runs.get(0).result().text());

        List<ProgramTask> pending = scheduler.pending("s1");
        assertEquals(1, pending.size(), "新任务必须保留在 pending");
        assertEquals("new", pending.get(0).prompt());
        assertEquals(200, pending.get(0).runAt());

        assertTrue(scheduler.tick(150).isEmpty(), "新任务未到期不得执行");
        var second = scheduler.tick(200);
        assertEquals(1, second.size());
        assertEquals("new", second.get(0).task().prompt());
        assertEquals(List.of("old", "new"), executed);
    }

    @Test
    void emptyMessageExceptionFallsBackToClassName() {
        var scheduler = new SessionProgramScheduler(task -> {
            return switch (task.taskId()) {
                case "silent" -> throw new SilentBoom();
                case "blank" -> throw new BlankBoom();
                default -> ProgramResult.success("ok");
            };
        });
        scheduler.schedule(task("silent", "s1", 10));
        scheduler.schedule(task("blank", "s1", 10));
        scheduler.schedule(task("good", "s1", 10));

        var runs = scheduler.tick(100);

        assertEquals(3, runs.size());
        assertEquals(ProgramResult.Status.FAILED, runFor(runs, "silent").result().status());
        assertEquals("SilentBoom", runFor(runs, "silent").result().error(),
            "message 为 null 时回退异常类名");
        assertEquals(ProgramResult.Status.FAILED, runFor(runs, "blank").result().status());
        assertEquals("BlankBoom", runFor(runs, "blank").result().error(),
            "message 为空白时回退异常类名");
        assertEquals(ProgramResult.Status.SUCCESS, runFor(runs, "good").result().status(),
            "空 message 异常不得阻断后续任务");
        assertTrue(scheduler.pending("s1").isEmpty());
    }

    @Test
    void errorWithoutMessageIsMappedToFailedAndLaterTasksContinue() {
        var scheduler = new SessionProgramScheduler(task -> {
            if (task.taskId().equals("boom")) throw new AssertionError();
            return ProgramResult.success("ok");
        });
        scheduler.schedule(task("boom", "s1", 10));
        scheduler.schedule(task("after", "s1", 10));

        var runs = scheduler.tick(100);

        assertEquals(2, runs.size(), "Error 不得逃出 tick");
        assertEquals(ProgramResult.Status.FAILED, runFor(runs, "boom").result().status());
        assertEquals("AssertionError", runFor(runs, "boom").result().error(),
            "Error 无 message 时回退类名");
        assertEquals(ProgramResult.Status.SUCCESS, runFor(runs, "after").result().status(),
            "Error 不得阻断后续任务");
        assertTrue(scheduler.pending("s1").isEmpty());
    }

    @Test
    void interruptedTaskStopsBatchAndRestoresFlag() {
        AtomicInteger executions = new AtomicInteger();
        var scheduler = new SessionProgramScheduler(task -> {
            executions.incrementAndGet();
            if (task.taskId().equals("b_interrupt")) throw new InterruptedException("stop");
            return ProgramResult.success("ok");
        });
        scheduler.schedule(task("a_before", "s1", 10));
        scheduler.schedule(task("b_interrupt", "s1", 10));
        scheduler.schedule(task("c_after", "s1", 10));

        try {
            var runs = scheduler.tick(100);

            assertEquals(2, runs.size(), "中断后停止本批：已执行任务 + 中断任务");
            assertEquals(List.of("a_before", "b_interrupt"), runIds(runs));
            assertEquals(ProgramResult.Status.SUCCESS, runs.get(0).result().status());
            assertEquals(ProgramResult.Status.CANCELLED, runs.get(1).result().status(),
                "InterruptedException 现在映射为 CANCELLED");
            assertEquals("interrupted", runs.get(1).result().error());
            assertTrue(Thread.currentThread().isInterrupted(), "必须恢复线程中断位");
            assertEquals(List.of("c_after"), ids(scheduler.pending("s1")),
                "后续到期任务必须留在 pending");
            assertEquals(2, executions.get(), "中断后不得继续执行后续任务");
        } finally {
            Thread.interrupted(); // 清理中断位，避免污染测试线程池
        }

        var rest = scheduler.tick(100);
        assertEquals(List.of("c_after"), runIds(rest), "清除中断后剩余任务可继续执行");
        assertTrue(scheduler.pending("s1").isEmpty());
        assertEquals(3, executions.get());
    }

    @Test
    void tickWithPresetInterruptDoesNotExecuteAndLeavesPending() {
        AtomicInteger executions = new AtomicInteger();
        var scheduler = new SessionProgramScheduler(task -> {
            executions.incrementAndGet();
            return ProgramResult.success("ok");
        });
        scheduler.schedule(task("a", "s1", 0));

        try {
            Thread.currentThread().interrupt();
            var runs = scheduler.tick(100);

            assertTrue(runs.isEmpty(), "中断位已置位时不得认领/执行任务");
            assertTrue(Thread.currentThread().isInterrupted(), "tick 不得清除既有中断位");
            assertEquals(List.of("a"), ids(scheduler.pending("s1")), "任务必须留在 pending");
            assertEquals(0, executions.get());
        } finally {
            Thread.interrupted(); // 清理中断位，避免污染测试线程池
        }

        var runs = scheduler.tick(100);
        assertEquals(List.of("a"), runIds(runs), "清理中断位后任务可正常执行");
        assertEquals(1, executions.get());
    }

    @Test
    void executorInterruptFlagStopsBatchButKeepsCurrentResult() {
        AtomicInteger executions = new AtomicInteger();
        var scheduler = new SessionProgramScheduler(task -> {
            executions.incrementAndGet();
            if (task.taskId().equals("b_flag")) {
                Thread.currentThread().interrupt();
                return ProgramResult.success("after-interrupt");
            }
            return ProgramResult.success("ok");
        });
        scheduler.schedule(task("a_before", "s1", 10));
        scheduler.schedule(task("b_flag", "s1", 10));
        scheduler.schedule(task("c_after", "s1", 10));

        try {
            var runs = scheduler.tick(100);

            assertEquals(2, runs.size(), "执行器置中断后停止本批");
            assertEquals(List.of("a_before", "b_flag"), runIds(runs));
            var flagged = runFor(runs, "b_flag").result();
            assertEquals(ProgramResult.Status.SUCCESS, flagged.status(), "正常返回的结果必须保留");
            assertEquals("after-interrupt", flagged.text());
            assertTrue(Thread.currentThread().isInterrupted(), "执行器置位的中断位必须保留");
            assertEquals(List.of("c_after"), ids(scheduler.pending("s1")),
                "后续到期任务必须留在 pending");
            assertEquals(2, executions.get());
        } finally {
            Thread.interrupted(); // 清理中断位，避免污染测试线程池
        }

        var rest = scheduler.tick(100);
        assertEquals(List.of("c_after"), runIds(rest), "清除中断后剩余任务可继续执行");
        assertEquals(3, executions.get());
    }

    @Test
    void cancelledResultStopsBatchAndLeavesRemainingPending() {
        AtomicInteger executions = new AtomicInteger();
        var scheduler = new SessionProgramScheduler(task -> {
            executions.incrementAndGet();
            if (task.taskId().equals("b_cancel")) {
                return ProgramResult.cancelled("用户停止");
            }
            return ProgramResult.success("ok");
        });
        scheduler.schedule(task("a_before", "s1", 10));
        scheduler.schedule(task("b_cancel", "s1", 10));
        scheduler.schedule(task("c_after", "s1", 10));

        var runs = scheduler.tick(100);

        assertEquals(2, runs.size(), "CANCELLED 结果后停止本批");
        assertEquals(List.of("a_before", "b_cancel"), runIds(runs));
        var cancelled = runFor(runs, "b_cancel").result();
        assertEquals(ProgramResult.Status.CANCELLED, cancelled.status(), "取消结果必须保留");
        assertEquals("用户停止", cancelled.error());
        assertFalse(Thread.currentThread().isInterrupted(), "CANCELLED 结果不应回写中断位");
        assertEquals(List.of("c_after"), ids(scheduler.pending("s1")),
            "后续到期任务必须留在 pending");
        assertEquals(2, executions.get());

        var rest = scheduler.tick(100);
        assertEquals(List.of("c_after"), runIds(rest), "后续 tick 可继续执行剩余任务");
        assertEquals(3, executions.get());
    }

    @Test
    void sameTaskIdAcrossSessionsIsIndependentAndCancelIsScoped() {
        List<String> executed = new CopyOnWriteArrayList<>();
        var scheduler = new SessionProgramScheduler(task -> {
            executed.add(task.sessionId() + "/" + task.taskId());
            return ProgramResult.success("ok");
        });
        scheduler.schedule(task("job", "s1", 10, "s1 的 job"));
        scheduler.schedule(task("job", "s2", 10, "s2 的 job"));

        assertEquals(List.of("job"), ids(scheduler.pending("s1")));
        assertEquals(List.of("job"), ids(scheduler.pending("s2")));

        assertTrue(scheduler.cancel("s1", "job"));
        assertTrue(scheduler.pending("s1").isEmpty());
        assertEquals(List.of("job"), ids(scheduler.pending("s2")),
            "cancel(s1, job) 不得影响其它会话的同名任务");

        var runs = scheduler.tick(100);
        assertEquals(1, runs.size(), "只有 s2 的任务应执行");
        assertEquals("s2", runs.get(0).task().sessionId());
        assertEquals(List.of("s2/job"), executed);
    }

    @Test
    void nullSessionArgumentsAreTolerated() {
        var scheduler = new SessionProgramScheduler(task -> ProgramResult.success("ok"));
        scheduler.schedule(task("a", "s1", 10));

        assertTrue(scheduler.pending(null).isEmpty());
        assertDoesNotThrow(() -> scheduler.cancelSession(null));
        assertEquals(List.of("a"), ids(scheduler.pending("s1")),
            "cancelSession(null) 不得清空任务");
        assertFalse(scheduler.cancel(null, "a"));
        assertFalse(scheduler.cancel("s1", null));
        assertFalse(scheduler.cancel("s1", "missing"));
        assertTrue(scheduler.pending("unknown").isEmpty());
        assertThrows(RuntimeException.class, () -> scheduler.schedule(null));
    }

    @Test
    void programTaskValidatesRequiredFields() {
        assertThrows(IllegalArgumentException.class, () -> task(null, "s1", 0));
        assertThrows(IllegalArgumentException.class, () -> task("", "s1", 0));
        assertThrows(IllegalArgumentException.class, () -> task("   ", "s1", 0));
        assertThrows(IllegalArgumentException.class, () -> task("a", null, 0));
        assertThrows(IllegalArgumentException.class, () -> task("a", "", 0));
        assertThrows(IllegalArgumentException.class, () -> task("a", "   ", 0));
        assertThrows(IllegalArgumentException.class,
            () -> new ProgramTask("a", "s1", ProgramSource.LOOP, null, 0, Map.of()));
        assertThrows(IllegalArgumentException.class,
            () -> new ProgramTask("a", "s1", ProgramSource.LOOP, "", 0, Map.of()));
        assertThrows(IllegalArgumentException.class,
            () -> new ProgramTask("a", "s1", ProgramSource.LOOP, "   ", 0, Map.of()));
        assertThrows(IllegalArgumentException.class,
            () -> new ProgramTask("a", "s1", null, "prompt", 0, Map.of()));
        assertThrows(IllegalArgumentException.class,
            () -> new ProgramTask("a", "s1", ProgramSource.LOOP, "prompt", -1, Map.of()));

        var valid = new ProgramTask("a", "s1", ProgramSource.LOOP, "prompt", 0, null);
        assertEquals(Map.of(), valid.metadata(), "metadata=null 归一为空 Map");
    }

    @Test
    void programTaskMetadataIsReadOnlySnapshot() {
        Map<String, Object> input = new HashMap<>();
        input.put("k", "v");
        var task = new ProgramTask("a", "s1", ProgramSource.LOOP, "prompt", 0, input);

        input.put("k2", "v2");
        assertEquals(Map.of("k", "v"), task.metadata(), "构造时必须防御性拷贝");
        assertThrows(UnsupportedOperationException.class, () -> task.metadata().put("x", 1),
            "metadata 必须只读");
        assertThrows(UnsupportedOperationException.class, () -> task.metadata().remove("k"));
    }

    @Test
    void concurrentTicksExecuteDifferentTasksExactlyOnce() throws Exception {
        int taskCount = 8;
        Map<String, AtomicInteger> executions = new ConcurrentHashMap<>();
        var scheduler = new SessionProgramScheduler(task -> {
            executions.computeIfAbsent(task.taskId(), key -> new AtomicInteger()).incrementAndGet();
            return ProgramResult.success(task.taskId());
        });
        for (int i = 0; i < taskCount; i++) {
            scheduler.schedule(task("t" + i, "s1", 0));
        }

        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<List<ProgramScheduler.ProgramRun>> firstRuns = new AtomicReference<>();
        AtomicReference<List<ProgramScheduler.ProgramRun>> secondRuns = new AtomicReference<>();
        Thread first = Thread.ofVirtual().start(() -> {
            try {
                start.await();
                firstRuns.set(scheduler.tick(0));
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        });
        Thread second = Thread.ofVirtual().start(() -> {
            try {
                start.await();
                secondRuns.set(scheduler.tick(0));
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        });
        start.countDown();
        first.join(10_000);
        second.join(10_000);

        assertFalse(first.isAlive());
        assertFalse(second.isAlive());
        assertNull(failure.get(), () -> "tick 线程异常: " + failure.get());
        if (failure.get() != null) return;

        assertEquals(taskCount, executions.size(), "所有任务都应被执行");
        for (int i = 0; i < taskCount; i++) {
            AtomicInteger count = executions.get("t" + i);
            assertNotNull(count, "任务 t" + i + " 未被任何 tick 执行");
            assertEquals(1, count.get(), "任务 t" + i + " 必须恰好执行一次");
        }

        List<String> returned = new ArrayList<>(runIds(firstRuns.get()));
        returned.addAll(runIds(secondRuns.get()));
        assertEquals(taskCount, returned.size(), "两次 tick 的返回必须覆盖全部任务");
        assertEquals(taskCount, new HashSet<>(returned).size(), "返回结果不得重复");
        assertTrue(scheduler.pending("s1").isEmpty());
    }

    /** message 为 null 的异常。 */
    private static final class SilentBoom extends RuntimeException {
        private SilentBoom() {
            super();
        }
    }

    /** message 为空白字符串的异常。 */
    private static final class BlankBoom extends RuntimeException {
        private BlankBoom() {
            super("   ");
        }
    }
}
