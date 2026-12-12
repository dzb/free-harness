package com.jujin.harness.app.goal;

import com.jujin.harness.app.chat.program.ProgramExecutor;
import com.jujin.harness.app.chat.program.ProgramInboxStore;
import com.jujin.harness.app.chat.program.ProgramNotice;
import com.jujin.harness.app.chat.program.ProgramNoticeSink;
import com.jujin.harness.app.chat.program.ProgramResult;
import com.jujin.harness.app.chat.program.ProgramSource;
import com.jujin.harness.app.chat.program.ProgramTask;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Goal 自动推进停止通知：achieved/blocked/waiting/cancelled；继续下一轮不通知。 */
class GoalNoticeTest {

    private static final long NOW = 1_700_000_000_000L;

    private final AtomicLong clock = new AtomicLong(NOW);
    private final AtomicBoolean alive = new AtomicBoolean(true);
    private final List<ProgramNotice> notices = new CopyOnWriteArrayList<>();
    private ProgramNoticeSink sink = notices::add;
    private GoalStore store;
    private GoalAutoService service;

    private void setup(ProgramExecutor executor) {
        store = new GoalStore();
        assertTrue(store.create("s1", "把研究做完", "给出结论").ok());
        service = new GoalAutoService(store, executor, sid -> alive.get(), true,
            clock::get, direct(), sink);
    }

    private void enable(int maxRounds, int maxStagnant) {
        Goal goal = store.get("s1");
        var base = new GoalAutoState(false, 300_000, maxRounds, 0, 2 * 60 * 60_000L,
            0, 0, 0, 0, 0, 3, 0, maxStagnant, 0, GoalAutoState.STATUS_NEVER, "");
        assertTrue(store.setAuto("s1", base.enabledNow(clock.get(), goal.version())).ok());
    }

    private void runOnce(ProgramResult result) {
        service.runClaimed(new ProgramTask(GoalAutoService.TASK_ID, "s1",
            ProgramSource.GOAL, "推进", clock.get(), Map.of()));
    }

    private static java.util.concurrent.ExecutorService direct() {
        return new java.util.concurrent.AbstractExecutorService() {
            @Override public void shutdown() {}
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long t, java.util.concurrent.TimeUnit u) {
                return true;
            }
            @Override public void execute(Runnable r) { r.run(); }
        };
    }

    @Test
    void achievedNotifiesSuccess() {
        setup(task -> {
            store.update("s1", new GoalStore.Patch(GoalStatus.ACHIEVED, null, null,
                "研究结论", "完成"));
            return ProgramResult.success("done");
        });
        enable(10, 3);
        service.start();

        runOnce(ProgramResult.success("done"));

        assertEquals(1, notices.size());
        var n = notices.get(0);
        assertEquals(ProgramSource.GOAL, n.source());
        assertEquals(store.get("s1").id(), n.taskId());
        assertEquals("pn-goal-" + store.get("s1").id(), n.id());
        assertEquals(ProgramNotice.Status.SUCCESS, n.status());
        assertEquals("目标已达成", n.title());
    }

    @Test
    void stagnantBlockedNotifiesBlocked() {
        setup(task -> ProgramResult.success("no progress"));
        enable(10, 1);
        service.start();

        runOnce(ProgramResult.success("no progress"));

        assertEquals(1, notices.size());
        assertEquals(ProgramNotice.Status.BLOCKED, notices.get(0).status());
        assertEquals("目标自动推进受阻", notices.get(0).title());
        assertTrue(notices.get(0).summary().contains("无进展")
            || notices.get(0).summary().contains("停滞"), notices.get(0).summary());
    }

    @Test
    void budgetRoundsBlockedNotifies() {
        setup(task -> ProgramResult.success("no progress"));
        enable(1, 3);
        service.start();

        runOnce(ProgramResult.success("no progress"));

        assertEquals(1, notices.size());
        assertEquals(ProgramNotice.Status.BLOCKED, notices.get(0).status());
    }

    @Test
    void waitingAndCancelledNotify() {
        setup(task -> ProgramResult.waiting("等待审批"));
        enable(10, 3);
        service.start();
        runOnce(ProgramResult.waiting("等待审批"));
        assertEquals(ProgramNotice.Status.WAITING, notices.get(0).status());
        assertEquals("目标自动推进等待中", notices.get(0).title());

        setup(task -> ProgramResult.cancelled("用户停止"));
        enable(10, 3);
        service.start();
        runOnce(ProgramResult.cancelled("用户停止"));
        assertEquals(ProgramNotice.Status.CANCELLED, notices.get(1).status());
        assertEquals("目标自动推进已取消", notices.get(1).title());
    }

    @Test
    void continuingRoundsDoNotNotify() {
        setup(task -> ProgramResult.success("ok"));
        enable(10, 3);
        service.start();

        runOnce(ProgramResult.success("ok"));
        assertEquals(0, notices.size(), "自动继续下一轮不通知");
        assertTrue(store.getAuto("s1").enabled());

        runOnce(ProgramResult.success("ok"));
        assertEquals(0, notices.size());
    }

    @Test
    void stoppedStateEmitsOnlyOnce() {
        setup(task -> ProgramResult.success("no progress"));
        enable(1, 3);
        service.start();
        runOnce(ProgramResult.success("no progress"));
        assertEquals(1, notices.size());

        runOnce(ProgramResult.success("no progress"));
        assertEquals(1, notices.size(), "同一停止状态不得重复通知");
    }

    @Test
    void goalDeletedDoesNotNotify() {
        setup(task -> ProgramResult.success("ok"));
        enable(10, 3);
        service.start();
        store.clear("s1");

        runOnce(ProgramResult.success("ok"));

        assertTrue(notices.isEmpty());
    }

    @Test
    void sinkExceptionDoesNotBreakFinish() {
        sink = notice -> { throw new IllegalStateException("sink boom"); };
        setup(task -> ProgramResult.success("no progress"));
        enable(1, 3);
        service.start();

        runOnce(ProgramResult.success("no progress"));

        assertEquals(GoalStatus.BLOCKED, store.get("s1").status());
    }

    @Test
    void closedSessionDropsLateNotice() {
        var inbox = new ProgramInboxStore(false);
        sink = inbox;
        setup(task -> ProgramResult.success("no progress"));
        enable(1, 3);
        service.start();
        inbox.closeSession("s1");

        runOnce(ProgramResult.success("no progress"));

        assertTrue(inbox.list("s1", false).isEmpty());
    }

    @Test
    void openSessionResumesNotifications() {
        var inbox = new ProgramInboxStore(false);
        sink = inbox;
        setup(task -> ProgramResult.success("no progress"));
        enable(1, 3);
        service.start();
        inbox.closeSession("s1");
        runOnce(ProgramResult.success("no progress"));
        assertTrue(inbox.list("s1", false).isEmpty());

        inbox.openSession("s1");
        inbox.emit(new ProgramNotice("pn-x", "s1", ProgramSource.GOAL, "g1",
            ProgramNotice.Status.SUCCESS, "t", "s", System.currentTimeMillis(), 0L));
        assertEquals(1, inbox.list("s1", false).size());
    }

    @Test
    void userDisabledDuringRunSuppressesWaitingAndCancelled() {
        setup(task -> {
            store.updateAuto("s1", cur -> cur.stopped(clock.get()));
            return ProgramResult.waiting("等待审批");
        });
        enable(10, 3);
        service.start();

        runOnce(ProgramResult.waiting("等待审批"));
        assertTrue(notices.isEmpty(), "用户已停用 auto：WAITING 不得通知");

        setup(task -> {
            store.updateAuto("s1", cur -> cur.stopped(clock.get()));
            return ProgramResult.cancelled("用户停止");
        });
        enable(10, 3);
        service.start();
        runOnce(ProgramResult.cancelled("用户停止"));
        assertTrue(notices.isEmpty(), "用户已停用 auto：CANCELLED 不得通知");
    }
}
