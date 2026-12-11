package com.jujin.harness.app.chat.loop;

import com.jujin.harness.app.chat.program.ProgramExecutor;
import com.jujin.harness.app.chat.program.ProgramResult;
import com.jujin.harness.app.chat.program.ProgramTask;
import com.jujin.harness.app.chat.program.SessionProgramScheduler;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Loop 运行时：start 登记、interval/一次性、SKIPPED/WAITING、无主会话、stop。 */
class LoopServiceTest {

    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private LoopTaskStore store;
    private SessionProgramScheduler scheduler;
    private LoopService service;
    private TestExecutors.Direct dispatch;

    private void setup(ProgramExecutor executor) {
        setup(executor, sid -> true);
    }

    private void setup(ProgramExecutor executor, Predicate<String> sessionExists) {
        store = new LoopTaskStore();
        scheduler = new SessionProgramScheduler(task -> ProgramResult.success("unused"));
        dispatch = TestExecutors.direct();
        service = new LoopService(store, scheduler, executor, sessionExists, true,
            clock::get, dispatch);
    }

    private static LoopTask task(String id, long intervalMs, long nextRunAt) {
        return new LoopTask(id, "s1", "提示-" + id, intervalMs, nextRunAt, true,
            1_000L, 1_000L, 0L, LoopTask.NEVER, "");
    }

    private static List<String> ids(List<ProgramTask> tasks) {
        return tasks.stream().map(ProgramTask::taskId).toList();
    }

    @Test
    void startSchedulesEnabledAndCatchesUpOverdue() {
        setup(t -> ProgramResult.success("ok"));
        service.create(task("overdue", 60_000, clock.get() - 5_000));
        service.create(task("future", 60_000, clock.get() + 50_000));
        store.create(task("off", 60_000, 0)
            .withSchedule(60_000, 0, false, 1_000L));

        service.start();

        var pending = scheduler.pending("s1");
        assertEquals(List.of("overdue", "future"), ids(pending), "停用任务不登记");
        assertEquals(clock.get(), pending.get(0).runAt(), "过期任务按 now 补一次");
        assertEquals(clock.get() + 50_000, pending.get(1).runAt());
    }

    @Test
    void startDisablesTasksWhoseSessionIsGone() {
        setup(t -> ProgramResult.success("ok"), sid -> false);
        service.create(task("orphan", 60_000, clock.get()));

        service.start();

        var saved = store.get("s1", "orphan");
        assertFalse(saved.enabled(), "无主会话任务必须停用");
        assertEquals(0, saved.nextRunAt());
        assertTrue(scheduler.pending("s1").isEmpty());
    }

    @Test
    void intervalSuccessReschedulesFromNow() {
        setup(t -> ProgramResult.success("ok"));
        service.create(task("a", 60_000, clock.get()));
        clock.addAndGet(1_000);

        service.tick(clock.get());

        var saved = store.get("s1", "a");
        assertEquals(LoopTask.SUCCESS, saved.lastStatus());
        assertEquals(clock.get(), saved.lastRunAt());
        assertEquals(clock.get() + 60_000, saved.nextRunAt());
        assertTrue(saved.enabled());
        var pending = scheduler.pending("s1");
        assertEquals(List.of("a"), ids(pending), "interval 任务继续登记");
        assertEquals(saved.nextRunAt(), pending.get(0).runAt());
    }

    @Test
    void oneShotSuccessDisablesAndDoesNotReschedule() {
        setup(t -> ProgramResult.success("ok"));
        service.create(task("once", 0, clock.get()));
        clock.addAndGet(1_000);

        service.tick(clock.get());

        var saved = store.get("s1", "once");
        assertEquals(LoopTask.SUCCESS, saved.lastStatus());
        assertFalse(saved.enabled(), "一次性任务执行后关闭");
        assertEquals(0, saved.nextRunAt());
        assertTrue(scheduler.pending("s1").isEmpty());
    }

    @Test
    void skippedRetriesAfter60sThenContinues() {
        AtomicInteger calls = new AtomicInteger();
        setup(t -> calls.getAndIncrement() == 0
            ? ProgramResult.skipped("会话忙")
            : ProgramResult.success("ok"));
        service.create(task("a", 600_000, clock.get()));
        long start = clock.get();

        service.tick(start);

        var afterSkip = store.get("s1", "a");
        assertEquals(LoopTask.SKIPPED, afterSkip.lastStatus());
        assertEquals("会话忙", afterSkip.lastError());
        assertEquals(start + LoopService.SKIPPED_RETRY_MS, afterSkip.nextRunAt(),
            "SKIPPED 固定 60s 后重试");
        assertTrue(afterSkip.enabled());
        assertEquals(1, scheduler.pending("s1").size());

        clock.set(start + LoopService.SKIPPED_RETRY_MS);
        service.tick(clock.get());

        var afterRetry = store.get("s1", "a");
        assertEquals(LoopTask.SUCCESS, afterRetry.lastStatus());
        assertEquals(clock.get() + 600_000, afterRetry.nextRunAt(), "重试成功后回到 interval 节奏");
        assertEquals(2, calls.get());
    }

    @Test
    void waitingDisablesWithoutRetry() {
        setup(t -> ProgramResult.waiting("等待工具审批"));
        service.create(task("a", 60_000, clock.get()));

        service.tick(clock.get());

        var saved = store.get("s1", "a");
        assertEquals(LoopTask.WAITING, saved.lastStatus());
        assertEquals("等待工具审批", saved.lastError());
        assertFalse(saved.enabled(), "等待审批不自动重试，需 loop_update 重新启用");
        assertEquals(0, saved.nextRunAt());
        assertTrue(scheduler.pending("s1").isEmpty());
    }

    @Test
    void failureKeepsIntervalRunning() {
        setup(t -> ProgramResult.failed("boom"));
        service.create(task("a", 60_000, clock.get()));
        clock.addAndGet(1_000);

        service.tick(clock.get());

        var saved = store.get("s1", "a");
        assertEquals(LoopTask.FAILED, saved.lastStatus());
        assertEquals("boom", saved.lastError());
        assertEquals(clock.get() + 60_000, saved.nextRunAt());
        assertTrue(saved.enabled());
        assertEquals(List.of("a"), ids(scheduler.pending("s1")));
    }

    @Test
    void cancelledKeepsIntervalButEndsOneShot() {
        setup(t -> ProgramResult.cancelled("用户停止"));
        service.create(task("interval", 60_000, clock.get()));
        service.create(task("once", 0, clock.get()));

        service.tick(clock.get());

        var interval = store.get("s1", "interval");
        assertEquals(LoopTask.CANCELLED, interval.lastStatus());
        assertEquals(clock.get() + 60_000, interval.nextRunAt(), "取消按 interval 继续");
        assertTrue(interval.enabled());

        var once = store.get("s1", "once");
        assertEquals(LoopTask.CANCELLED, once.lastStatus());
        assertFalse(once.enabled(), "一次性任务取消后结束");
        assertEquals(0, once.nextRunAt());
    }

    @Test
    void taskDeletedDuringRunIsNotRevived() {
        setup(t -> {
            store.delete("s1", "a");
            return ProgramResult.success("ok");
        });
        service.create(task("a", 60_000, clock.get()));

        service.tick(clock.get());

        assertNull(store.get("s1", "a"));
        assertTrue(scheduler.pending("s1").isEmpty(), "删除的任务不得被重排复活");
    }

    @Test
    void taskDisabledDuringRunIsNotRescheduled() {
        long interval = 60_000;
        setup(t -> {
            store.apply("s1", "a",
                cur -> cur.withSchedule(interval, 0, false, clock.get()));
            return ProgramResult.success("ok");
        });
        service.create(task("a", interval, clock.get()));

        service.tick(clock.get());

        var saved = store.get("s1", "a");
        assertFalse(saved.enabled());
        assertEquals(0, saved.nextRunAt());
        assertTrue(scheduler.pending("s1").isEmpty());
    }

    @Test
    void sessionDeletedDuringRunDoesNotReschedule() {
        AtomicBoolean alive = new AtomicBoolean(true);
        setup(t -> ProgramResult.failed("boom"), sid -> alive.get());
        service.create(task("a", 60_000, clock.get()));
        alive.set(false);   // 执行前会话被删除

        service.tick(clock.get());

        var saved = store.get("s1", "a");
        assertEquals(LoopTask.FAILED, saved.lastStatus(), "结果照记");
        assertFalse(saved.enabled(), "会话已删除：即使 FAILED 也不再重排");
        assertEquals(0, saved.nextRunAt());
        assertTrue(scheduler.pending("s1").isEmpty());
    }

    @Test
    void finishUsesLatestIntervalChangedDuringRun() {
        setup(t -> {
            var upd = service.update("s1", "a",
                new LoopService.Patch(null, 120_000L, null, false));
            assertTrue(upd.ok());
            return ProgramResult.success("ok");
        });
        service.create(task("a", 60_000, clock.get()));

        service.tick(clock.get());

        var saved = store.get("s1", "a");
        assertEquals(120_000, saved.intervalMs(), "执行中改 interval 生效");
        assertEquals(clock.get() + 120_000, saved.nextRunAt(), "finish 必须基于最新任务计算");
        assertEquals(1, scheduler.pending("s1").size(), "同键重排不产生重复条目");
    }

    @Test
    void updateReschedulesAndDisableCancels() {
        setup(t -> ProgramResult.success("ok"));
        service.create(task("a", 60_000, clock.get() + 30_000));

        var shortened = service.update("s1", "a", new LoopService.Patch(null, 120_000L, null, false));
        assertTrue(shortened.ok());
        assertEquals(clock.get() + 120_000, shortened.task().nextRunAt(), "改间隔从 now 重算");
        assertEquals(shortened.task().nextRunAt(), scheduler.pending("s1").get(0).runAt());

        var disabled = service.update("s1", "a", new LoopService.Patch(null, null, false, false));
        assertTrue(disabled.ok());
        assertFalse(disabled.task().enabled());
        assertTrue(scheduler.pending("s1").isEmpty(), "停用后撤销调度");

        var runNow = service.update("s1", "a", new LoopService.Patch(null, null, true, true));
        assertTrue(runNow.ok());
        assertTrue(runNow.task().enabled());
        assertEquals(clock.get(), runNow.task().nextRunAt());
        assertEquals(1, scheduler.pending("s1").size());
    }

    @Test
    void stopPreventsClaimAndDispatch() {
        setup(t -> ProgramResult.success("ok"));
        service.create(task("a", 60_000, clock.get()));

        service.stop();
        service.tick(clock.get());

        assertEquals(0, dispatch.executions.get(), "stop 后不得执行任务");
        assertTrue(dispatch.isShutdown(), "stop 必须关闭派发执行器");
        assertEquals(List.of("a"), ids(scheduler.pending("s1")), "任务保留在 pending");
        service.stop();   // 幂等
    }

    @Test
    void interruptedTickDoesNotClaim() {
        setup(t -> ProgramResult.success("ok"));
        service.create(task("a", 60_000, clock.get()));
        try {
            Thread.currentThread().interrupt();
            service.tick(clock.get());
            assertEquals(0, dispatch.executions.get());
            assertEquals(List.of("a"), ids(scheduler.pending("s1")), "中断时不得领取任务");
        } finally {
            Thread.interrupted();
        }
    }
}
