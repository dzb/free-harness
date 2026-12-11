package com.jujin.harness.app.goal;

import com.jujin.harness.app.chat.program.ProgramExecutor;
import com.jujin.harness.app.chat.program.ProgramResult;
import com.jujin.harness.app.chat.program.ProgramSource;
import com.jujin.harness.app.chat.program.ProgramTask;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 目标自动推进：预算/熔断/WAITING/SKIPPED/无主/停止。 */
class GoalAutoServiceTest {

    private static final long NOW = 1_700_000_000_000L;

    private final AtomicLong clock = new AtomicLong(NOW);
    private final AtomicBoolean alive = new AtomicBoolean(true);
    private final AtomicInteger executions = new AtomicInteger();
    private final AtomicReference<ProgramResult> result =
        new AtomicReference<>(ProgramResult.success("ok"));
    private GoalStore store;
    private GoalAutoService service;

    private void setup() {
        setup(task -> result.get());
    }

    private void setup(ProgramExecutor executor) {
        store = new GoalStore();
        assertTrue(store.create("s1", "把研究做完", "给出结论").ok());
        service = new GoalAutoService(store, task -> {
            executions.incrementAndGet();
            return executor.execute(task);
        }, sid -> alive.get(), true, clock::get, direct());
    }

    private void enable(int maxRounds, long intervalMs, long maxDurationMs,
                        int maxErrors, int maxStagnant) {
        Goal goal = store.get("s1");
        var base = new GoalAutoState(false, intervalMs, maxRounds, 0, maxDurationMs, 0, 0, 0,
            0, 0, maxErrors, 0, maxStagnant, 0, GoalAutoState.STATUS_NEVER, "");
        assertTrue(store.setAuto("s1", base.enabledNow(clock.get(), goal.version())).ok());
    }

    private void enableDefaults() {
        enable(10, 300_000, 2 * 60 * 60_000L, 3, 3);
    }

    private void runOnce() {
        service.runClaimed(new ProgramTask(GoalAutoService.TASK_ID, "s1", ProgramSource.GOAL,
            "推进", clock.get(), Map.of()));
    }

    @Test
    void tickRunsAndReschedulesAtInterval() {
        setup();
        enableDefaults();
        service.start();

        service.tick(clock.get());
        assertEquals(1, executions.get());
        var auto = store.getAuto("s1");
        assertEquals(1, auto.roundsUsed());
        assertEquals(GoalAutoState.STATUS_SUCCESS, auto.lastStatus());
        assertTrue(auto.enabled());
        assertEquals(clock.get() + 300_000, auto.nextRunAt());

        service.tick(clock.get());
        assertEquals(1, executions.get(), "未到 nextRunAt 不执行");

        clock.set(auto.nextRunAt());
        service.tick(clock.get());
        assertEquals(2, executions.get());
    }

    @Test
    void maxRoundsBlocksGoalAndDisablesAuto() {
        setup();
        enable(1, 300_000, 0, 5, 5);

        runOnce();

        var auto = store.getAuto("s1");
        assertFalse(auto.enabled());
        assertEquals(0, auto.nextRunAt());
        var goal = store.get("s1");
        assertEquals(GoalStatus.BLOCKED, goal.status());
        assertTrue(goal.statusReason().contains("预算耗尽"), goal.statusReason());
    }

    @Test
    void durationBudgetBlocksGoal() {
        setup();
        enable(10, 300_000, 60_000, 5, 5);
        clock.addAndGet(61_000);

        runOnce();

        var auto = store.getAuto("s1");
        assertFalse(auto.enabled());
        assertEquals(GoalStatus.BLOCKED, store.get("s1").status());
        assertTrue(store.get("s1").statusReason().contains("时长"));
    }

    @Test
    void consecutiveErrorsBlockGoal() {
        setup();
        enable(10, 300_000, 0, 2, 10);
        result.set(ProgramResult.failed("boom"));

        runOnce();
        assertTrue(store.getAuto("s1").enabled(), "第一次失败未达阈值");
        runOnce();

        var auto = store.getAuto("s1");
        assertFalse(auto.enabled());
        assertEquals(2, auto.consecutiveErrors());
        assertEquals(GoalStatus.BLOCKED, store.get("s1").status());
        assertTrue(store.get("s1").statusReason().contains("连续失败"));
    }

    @Test
    void stagnationBlocksWhenGoalVersionDoesNotChange() {
        setup();
        enable(10, 300_000, 0, 10, 2);

        runOnce();
        assertEquals(1, store.getAuto("s1").stagnantRounds());
        assertTrue(store.getAuto("s1").enabled());
        runOnce();

        var auto = store.getAuto("s1");
        assertFalse(auto.enabled());
        assertEquals(2, auto.stagnantRounds());
        assertEquals(GoalStatus.BLOCKED, store.get("s1").status());
        assertTrue(store.get("s1").statusReason().contains("无进展"));
    }

    @Test
    void progressResetsStagnation() {
        setup(task -> {
            var goal = store.get("s1");
            var id = goal == null ? 0 : goal.version();
            store.update("s1", new GoalStore.Patch(null, "推进到 " + id, null, null, null));
            return ProgramResult.success("ok");
        });
        enable(10, 300_000, 0, 10, 2);

        runOnce();
        runOnce();
        runOnce();

        var auto = store.getAuto("s1");
        assertTrue(auto.enabled(), "每轮 goal.version 前进，不得触发停滞熔断");
        assertEquals(0, auto.stagnantRounds());
        assertEquals(3, auto.roundsUsed());
    }

    @Test
    void waitingDisablesWithoutBlockingOrCount() {
        setup();
        result.set(ProgramResult.waiting("等待工具审批"));
        enableDefaults();

        runOnce();

        var auto = store.getAuto("s1");
        assertFalse(auto.enabled());
        assertEquals(0, auto.roundsUsed(), "WAITING 不消耗轮次");
        assertEquals(0, auto.nextRunAt());
        assertEquals(GoalStatus.PURSUING, store.get("s1").status(), "WAITING 不把目标置 blocked");
    }

    @Test
    void skippedRetriesIn60sWithoutCount() {
        setup();
        result.set(ProgramResult.skipped("会话忙"));
        enableDefaults();

        runOnce();

        var auto = store.getAuto("s1");
        assertTrue(auto.enabled());
        assertEquals(0, auto.roundsUsed());
        assertEquals(clock.get() + GoalAutoService.SKIPPED_RETRY_MS, auto.nextRunAt());
        assertEquals(GoalAutoState.STATUS_SKIPPED, auto.lastStatus());
    }

    @Test
    void cancelledStopsAutoWithoutBlocking() {
        setup();
        result.set(ProgramResult.cancelled("用户停止"));
        enableDefaults();

        runOnce();

        var auto = store.getAuto("s1");
        assertFalse(auto.enabled());
        assertEquals(GoalAutoState.STATUS_CANCELLED, auto.lastStatus());
        assertEquals(GoalStatus.PURSUING, store.get("s1").status());
    }

    @Test
    void missingSessionDisablesAuto() {
        setup();
        enableDefaults();
        alive.set(false);

        runOnce();

        assertFalse(store.getAuto("s1").enabled());
        assertEquals(0, executions.get(), "无主会话不得发起轮次");
    }

    @Test
    void achievedDuringRunStopsAutoWithoutBlock() {
        setup(task -> {
            store.update("s1", new GoalStore.Patch(GoalStatus.ACHIEVED, null, null,
                "完成", "验收通过"));
            return ProgramResult.success("done");
        });
        enableDefaults();

        runOnce();

        assertFalse(store.getAuto("s1").enabled());
        assertEquals(GoalStatus.ACHIEVED, store.get("s1").status());
    }

    @Test
    void disabledAutoDoesNothing() {
        setup();
        // 未开启 auto
        runOnce();
        assertEquals(0, executions.get());
        assertFalse(store.getAuto("s1").enabled());
    }

    @Test
    void startSkipsNonPursuingGoalAndDisablesItsAuto() {
        setup();
        store.create("s2", "暂停目标", "");
        store.update("s2", new GoalStore.Patch(GoalStatus.PAUSED, null, null, null, null));
        store.setAuto("s2", GoalAutoState.disabled()
            .enabledNow(clock.get(), store.get("s2").version()));
        enableDefaults();

        service.start();
        service.tick(clock.get());

        assertFalse(store.getAuto("s2").enabled(), "非 pursuing 目标启动时停用 auto");
        assertEquals(1, executions.get(), "只推进 pursuing 目标");
    }

    @Test
    void stopPreventsTick() {
        setup();
        enableDefaults();
        service.start();

        service.stop();
        service.tick(clock.get());

        assertEquals(0, executions.get());
        service.stop();   // 幂等
    }

    private static ExecutorService direct() {
        return new AbstractExecutorService() {
            @Override public void execute(Runnable command) { command.run(); }
            @Override public void shutdown() { }
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) {
                return true;
            }
        };
    }
}
