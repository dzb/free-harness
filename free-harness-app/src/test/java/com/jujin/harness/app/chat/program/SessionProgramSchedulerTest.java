package com.jujin.harness.app.chat.program;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 内存程序轮调度：登记/替换、取消、排序、tick 执行、取消/中断停批与异常隔离。 */
class SessionProgramSchedulerTest {

    private static final ProgramExecutor NOOP = task -> ProgramResult.success("ok");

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

    @Test
    void pendingSortsByRunAtAndScheduleReplacesSameTaskId() {
        var scheduler = new SessionProgramScheduler(NOOP);
        scheduler.schedule(task("c", "s1", 300));
        scheduler.schedule(task("a", "s1", 100));
        scheduler.schedule(task("b", "s1", 200));
        scheduler.schedule(task("other", "s2", 50));

        assertEquals(List.of("a", "b", "c"), ids(scheduler.pending("s1")));
        assertEquals(List.of("other"), ids(scheduler.pending("s2")));

        scheduler.schedule(task("a", "s1", 400, "替换后的提示"));
        List<ProgramTask> pending = scheduler.pending("s1");
        assertEquals(List.of("b", "c", "a"), ids(pending), "同会话同 taskId 替换并按新 runAt 重排");
        assertEquals(3, pending.size());
        assertEquals("替换后的提示", pending.get(2).prompt());
    }

    @Test
    void sameTaskIdAcrossSessionsIsIndependent() {
        var scheduler = new SessionProgramScheduler(task -> ProgramResult.success("ok"));
        scheduler.schedule(task("job", "s1", 100, "s1 的 job"));
        scheduler.schedule(task("job", "s2", 100, "s2 的 job"));

        assertEquals(2, scheduler.pending("s1").size() + scheduler.pending("s2").size(),
            "不同会话可复用同一 taskId");
        assertEquals("s1 的 job", scheduler.pending("s1").get(0).prompt());
        assertEquals("s2 的 job", scheduler.pending("s2").get(0).prompt());

        scheduler.schedule(task("job", "s1", 150, "替换 s1 的 job"));
        assertEquals("替换 s1 的 job", scheduler.pending("s1").get(0).prompt(), "替换只影响本会话");
        assertEquals("s2 的 job", scheduler.pending("s2").get(0).prompt());

        assertTrue(scheduler.cancel("s1", "job"));
        assertFalse(scheduler.cancel("s1", "job"), "第二次取消已不存在");
        assertTrue(scheduler.pending("s1").isEmpty());
        assertEquals(List.of("job"), ids(scheduler.pending("s2")), "cancel 不得跨会话");

        List<ProgramScheduler.ProgramRun> runs = scheduler.tick(200);
        assertEquals(1, runs.size(), "另一个会话的任务照常执行");
        assertEquals("s2", runs.get(0).task().sessionId());
    }

    @Test
    void cancelReportsExistenceAndCancelSessionScopesToOneSession() {
        var scheduler = new SessionProgramScheduler(NOOP);
        assertFalse(scheduler.cancel("s1", "missing"));
        assertFalse(scheduler.cancel(null, "a"), "null sessionId 视为不存在");
        assertFalse(scheduler.cancel("s1", null), "null taskId 视为不存在");
        assertTrue(scheduler.pending(null).isEmpty());

        scheduler.schedule(task("a", "s1", 100));
        scheduler.schedule(task("b", "s1", 200));
        scheduler.schedule(task("c", "s2", 100));

        assertTrue(scheduler.cancel("s1", "a"));
        assertEquals(List.of("b"), ids(scheduler.pending("s1")));

        scheduler.cancelSession("s1");
        assertTrue(scheduler.pending("s1").isEmpty());
        assertEquals(List.of("c"), ids(scheduler.pending("s2")), "不误删其它会话");
    }

    @Test
    void tickRunsDueTasksInRunAtOrderAndRemovesThem() {
        List<String> executed = new ArrayList<>();
        var scheduler = new SessionProgramScheduler(task -> {
            executed.add(task.taskId());
            return ProgramResult.success("done-" + task.taskId());
        });
        scheduler.schedule(task("late", "s1", 300));
        scheduler.schedule(task("early", "s1", 100));
        scheduler.schedule(task("mid", "s1", 200));

        List<ProgramScheduler.ProgramRun> runs = scheduler.tick(200);

        assertEquals(List.of("early", "mid"), executed);
        assertEquals(List.of("early", "mid"), runIds(runs));
        assertEquals("done-early", runs.get(0).result().text());
        assertEquals(ProgramResult.Status.SUCCESS, runs.get(0).result().status());

        assertEquals(List.of("late"), ids(scheduler.pending("s1")), "执行后移除，不自动重排");
        assertTrue(scheduler.tick(200).isEmpty(), "已执行任务不会再次到期");
        assertEquals(List.of("late"), ids(scheduler.pending("s1")));
    }

    @Test
    void executionFailureMapsToFailedWithoutBlockingLaterTasks() {
        var scheduler = new SessionProgramScheduler(task -> {
            if (task.taskId().equals("a_bad")) {
                throw new IllegalStateException("boom");
            }
            if (task.taskId().equals("b_busy")) {
                return ProgramResult.skipped("会话忙");
            }
            return ProgramResult.success("fine");
        });
        scheduler.schedule(task("a_bad", "s1", 10));
        scheduler.schedule(task("b_busy", "s1", 10));
        scheduler.schedule(task("c_good", "s1", 10));

        List<ProgramScheduler.ProgramRun> runs = scheduler.tick(100);

        assertEquals(3, runs.size(), "单个失败不阻断后续任务");
        assertEquals(ProgramResult.Status.FAILED, runs.get(0).result().status());
        assertEquals("boom", runs.get(0).result().error());
        assertEquals(ProgramResult.Status.SKIPPED, runs.get(1).result().status());
        assertEquals("会话忙", runs.get(1).result().error());
        assertEquals(ProgramResult.Status.SUCCESS, runs.get(2).result().status());
        assertTrue(scheduler.pending("s1").isEmpty());
    }

    @Test
    void errorIsMappedToFailedWithoutBlockingLaterTasks() {
        var scheduler = new SessionProgramScheduler(task -> {
            if (task.taskId().equals("a_error")) {
                throw new AssertionError("断言崩了");
            }
            return ProgramResult.success("fine");
        });
        scheduler.schedule(task("a_error", "s1", 10));
        scheduler.schedule(task("b_good", "s1", 10));

        List<ProgramScheduler.ProgramRun> runs = scheduler.tick(100);

        assertEquals(2, runs.size(), "Error 不得逃出 tick");
        assertEquals(ProgramResult.Status.FAILED, runs.get(0).result().status());
        assertEquals("断言崩了", runs.get(0).result().error());
        assertEquals(ProgramResult.Status.SUCCESS, runs.get(1).result().status());
        assertTrue(scheduler.pending("s1").isEmpty());
    }

    @Test
    void cancelledResultStopsBatchAndLeavesRemainingPending() {
        AtomicInteger executions = new AtomicInteger();
        var scheduler = new SessionProgramScheduler(task -> {
            executions.incrementAndGet();
            return task.taskId().equals("a_cancel")
                ? ProgramResult.cancelled("用户停止")
                : ProgramResult.success("ok");
        });
        scheduler.schedule(task("a_cancel", "s1", 10));
        scheduler.schedule(task("b_after", "s1", 10));

        List<ProgramScheduler.ProgramRun> runs = scheduler.tick(100);

        assertEquals(1, runs.size(), "CANCELLED 后停止本批");
        assertEquals("a_cancel", runs.get(0).task().taskId());
        assertEquals(ProgramResult.Status.CANCELLED, runs.get(0).result().status());
        assertEquals("用户停止", runs.get(0).result().error());
        assertFalse(Thread.currentThread().isInterrupted(), "CANCELLED 不等于线程中断");
        assertEquals(1, executions.get());
        assertEquals(List.of("b_after"), ids(scheduler.pending("s1")), "后续任务留在 pending");
    }

    @Test
    void interruptedExceptionMapsToCancelledStopsBatchAndRestoresFlag() {
        AtomicInteger executions = new AtomicInteger();
        var scheduler = new SessionProgramScheduler(task -> {
            executions.incrementAndGet();
            if (task.taskId().equals("a_interrupted")) {
                throw new InterruptedException("stop");
            }
            return ProgramResult.success("ok");
        });
        scheduler.schedule(task("a_interrupted", "s1", 10));
        scheduler.schedule(task("b_after", "s1", 10));

        try {
            List<ProgramScheduler.ProgramRun> runs = scheduler.tick(100);

            assertEquals(1, runs.size(), "中断后停止本批");
            assertEquals("a_interrupted", runs.get(0).task().taskId());
            assertEquals(ProgramResult.Status.CANCELLED, runs.get(0).result().status(),
                "InterruptedException 映射为 CANCELLED 而非 FAILED");
            assertEquals("interrupted", runs.get(0).result().error());
            assertTrue(Thread.currentThread().isInterrupted(), "必须恢复中断位");
            assertEquals(List.of("b_after"), ids(scheduler.pending("s1")),
                "后续到期任务留在 pending，等待下一次 tick");
            assertEquals(1, executions.get(), "中断后不再执行后续任务");
        } finally {
            Thread.interrupted(); // 清除中断位，避免污染测试线程池
        }

        List<ProgramScheduler.ProgramRun> rest = scheduler.tick(100);
        assertEquals(List.of("b_after"), runIds(rest), "中断清除后剩余任务可继续执行");
    }

    @Test
    void interruptedBeforeTickLeavesEverythingPending() {
        AtomicInteger executions = new AtomicInteger();
        var scheduler = new SessionProgramScheduler(task -> {
            executions.incrementAndGet();
            return ProgramResult.success("ok");
        });
        scheduler.schedule(task("a", "s1", 10));
        scheduler.schedule(task("b", "s1", 10));

        try {
            Thread.currentThread().interrupt();
            assertTrue(scheduler.tick(100).isEmpty(), "已中断的 tick 不得认领任务");
            assertEquals(0, executions.get());
            assertEquals(List.of("a", "b"), ids(scheduler.pending("s1")), "任务全部留在 pending");
        } finally {
            Thread.interrupted(); // 清除中断位
        }

        assertEquals(2, scheduler.tick(100).size(), "中断清除后任务可正常执行");
        assertTrue(scheduler.pending("s1").isEmpty());
    }

    @Test
    void executorInterruptAfterReturnStopsBatchButKeepsResult() {
        AtomicInteger executions = new AtomicInteger();
        var scheduler = new SessionProgramScheduler(task -> {
            executions.incrementAndGet();
            if (task.taskId().equals("a_stop")) {
                Thread.currentThread().interrupt();
            }
            return ProgramResult.success("结果-" + task.taskId());
        });
        scheduler.schedule(task("a_stop", "s1", 10));
        scheduler.schedule(task("b_after", "s1", 10));

        try {
            List<ProgramScheduler.ProgramRun> runs = scheduler.tick(100);

            assertEquals(1, runs.size(), "执行器置中断后停止本批");
            assertEquals("a_stop", runs.get(0).task().taskId());
            assertEquals(ProgramResult.Status.SUCCESS, runs.get(0).result().status(),
                "正常返回的结果必须保留，不能被吞成败");
            assertEquals("结果-a_stop", runs.get(0).result().text());
            assertTrue(Thread.currentThread().isInterrupted(), "执行器置位的中断位应保留");
            assertEquals(1, executions.get());
            assertEquals(List.of("b_after"), ids(scheduler.pending("s1")));
        } finally {
            Thread.interrupted(); // 清除中断位，避免污染测试线程池
        }
    }

    @Test
    void claimDueTakesAllDueTasksInOrderWithoutExecuting() {
        AtomicInteger executions = new AtomicInteger();
        var scheduler = new SessionProgramScheduler(task -> {
            executions.incrementAndGet();
            return ProgramResult.success("ok");
        });
        scheduler.schedule(task("late", "s1", 300));
        scheduler.schedule(task("early", "s1", 100));
        scheduler.schedule(task("mid", "s2", 200));

        List<ProgramTask> claimed = scheduler.claimDue(200);

        assertEquals(List.of("early", "mid"), claimed.stream().map(ProgramTask::taskId).toList());
        assertEquals(0, executions.get(), "claimDue 只领取，不执行");
        assertTrue(scheduler.pending("s2").isEmpty(), "到期任务已被取走");
        assertEquals(List.of("late"), ids(scheduler.pending("s1")), "未到期任务保留");
        assertTrue(scheduler.claimDue(200).isEmpty(), "领取过的任务不会被再次领取");
    }

    @Test
    void claimDueDoesNotClaimWhenInterrupted() {
        var scheduler = new SessionProgramScheduler(task -> ProgramResult.success("ok"));
        scheduler.schedule(task("a", "s1", 10));
        try {
            Thread.currentThread().interrupt();
            assertTrue(scheduler.claimDue(100).isEmpty(), "中断后不得领取任务");
            assertEquals(List.of("a"), ids(scheduler.pending("s1")), "任务留在 pending");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void claimDueDoesNotStopOnAnyResultSemantics() {
        // claimDue 没有执行结果，因此不存在 CANCELLED 停批：一次领取全部到期任务。
        var scheduler = new SessionProgramScheduler(task -> ProgramResult.cancelled("x"));
        scheduler.schedule(task("a", "s1", 10));
        scheduler.schedule(task("b", "s1", 10));
        scheduler.schedule(task("c", "s2", 10));

        assertEquals(3, scheduler.claimDue(10).size());
        assertTrue(scheduler.tick(1000).isEmpty(), "全部已被领取，不再执行");
    }

    @Test
    void nullResultFromExecutorIsReportedAsFailed() {
        var scheduler = new SessionProgramScheduler(task -> null);
        scheduler.schedule(task("a", "s1", 0));

        var runs = scheduler.tick(0);

        assertEquals(1, runs.size());
        assertEquals(ProgramResult.Status.FAILED, runs.get(0).result().status());
    }

    @Test
    void concurrentTicksExecuteTheSameTaskOnlyOnce() throws Exception {
        AtomicInteger executions = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        var scheduler = new SessionProgramScheduler(task -> {
            executions.incrementAndGet();
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("执行器未在 5s 内被放行");
            }
            return ProgramResult.success("ok");
        });
        scheduler.schedule(task("a", "s1", 0));

        AtomicReference<List<ProgramScheduler.ProgramRun>> firstRuns = new AtomicReference<>();
        AtomicReference<Throwable> tickFailure = new AtomicReference<>();
        Thread first = new Thread(() -> {
            try {
                firstRuns.set(scheduler.tick(1000));
            } catch (Throwable t) {
                tickFailure.compareAndSet(null, t);
            }
        }, "tick-1");
        first.start();
        assertTrue(entered.await(5, TimeUnit.SECONDS), "第一个 tick 应已认领任务并开始执行");

        // 第一个 tick 仍阻塞在执行器中：第二个 tick 必须看到任务已被取走。
        assertTrue(scheduler.tick(1000).isEmpty());
        assertEquals(1, executions.get());

        release.countDown();
        first.join(5000);
        assertFalse(first.isAlive());
        assertNull(tickFailure.get(), () -> "tick 线程异常: " + tickFailure.get());
        assertEquals(1, runsCount(firstRuns.get()), "第一个 tick 应返回一条结果");
        assertEquals(ProgramResult.Status.SUCCESS, firstRuns.get().get(0).result().status(),
            "执行器超时异常不得被 catch Throwable 吞成 FAILED 而让用例假绿");
        assertEquals("ok", firstRuns.get().get(0).result().text());
        assertEquals(1, executions.get(), "并发 tick 不得重复执行同一任务");
        assertTrue(scheduler.pending("s1").isEmpty());
    }

    private static int runsCount(List<ProgramScheduler.ProgramRun> runs) {
        return runs == null ? -1 : runs.size();
    }
}
