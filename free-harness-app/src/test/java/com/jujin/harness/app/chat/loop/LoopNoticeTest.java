package com.jujin.harness.app.chat.loop;

import com.jujin.harness.app.chat.program.ProgramInboxStore;
import com.jujin.harness.app.chat.program.ProgramNotice;
import com.jujin.harness.app.chat.program.ProgramNoticeSink;
import com.jujin.harness.app.chat.program.ProgramResult;
import com.jujin.harness.app.chat.program.ProgramSource;
import com.jujin.harness.app.chat.program.SessionProgramScheduler;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Loop 终态通知：一次性终态/WAITING；周期普通成功失败不通知；clear 后迟到丢弃。 */
class LoopNoticeTest {

    private final AtomicLong clock = new AtomicLong(1_000_000L);
    private final AtomicBoolean alive = new AtomicBoolean(true);
    private final List<ProgramNotice> notices = new CopyOnWriteArrayList<>();
    private ProgramNoticeSink sink = notices::add;
    private LoopTaskStore store;
    private LoopService service;

    private void setup(com.jujin.harness.app.chat.program.ProgramExecutor executor) {
        store = new LoopTaskStore();
        var scheduler = new SessionProgramScheduler(task -> ProgramResult.success("unused"));
        service = new LoopService(store, scheduler, executor, sid -> alive.get(), true,
            clock::get, TestExecutors.direct(), sink);
    }

    private static LoopTask task(String id, long intervalMs) {
        return new LoopTask(id, "s1", "提示", intervalMs, 1_000_000L, true,
            1_000L, 1_000L, 0L, LoopTask.NEVER, "");
    }

    private void tick() {
        service.tick(clock.get());
    }

    @Test
    void oneShotSuccessNotifies() {
        setup(t -> ProgramResult.success("完成摘要"));
        service.create(task("one", 0));

        tick();

        assertEquals(1, notices.size());
        var n = notices.get(0);
        assertEquals(ProgramSource.LOOP, n.source());
        assertEquals("one", n.taskId());
        assertEquals("pn-loop-one", n.id());
        assertEquals(ProgramNotice.Status.SUCCESS, n.status());
        assertEquals("循环任务完成", n.title());
        assertTrue(n.summary().contains("完成摘要"), n.summary());
    }

    @Test
    void oneShotFailureAndCancelledNotify() {
        setup(t -> ProgramResult.failed("测试挂了"));
        service.create(task("fail", 0));
        tick();
        assertEquals(ProgramNotice.Status.FAILED, notices.get(0).status());
        assertEquals("循环任务失败", notices.get(0).title());

        setup(t -> ProgramResult.cancelled("用户停止"));
        service.create(task("cancel", 0));
        tick();
        var cancelled = notices.get(1);
        assertEquals(ProgramNotice.Status.CANCELLED, cancelled.status());
        assertEquals("循环任务已取消", cancelled.title());
    }

    @Test
    void waitingNotifiesButPeriodicSuccessDoesNot() {
        setup(t -> ProgramResult.waiting("等待审批"));
        service.create(task("wait", 60_000));
        tick();
        assertEquals(ProgramNotice.Status.WAITING, notices.get(0).status());
        assertEquals("循环任务等待处理", notices.get(0).title());

        setup(t -> ProgramResult.success("ok"));
        service.create(task("periodic", 60_000));
        tick();
        assertEquals(1, notices.size(), "周期任务普通成功不通知");
        assertTrue(store.get("s1", "periodic").enabled(), "周期任务继续调度");
    }

    @Test
    void periodicFailureDoesNotNotify() {
        setup(t -> ProgramResult.failed("轮次失败"));
        service.create(task("periodic", 60_000));
        tick();
        assertEquals(0, notices.size());
        assertTrue(store.get("s1", "periodic").enabled());
    }

    @Test
    void sinkExceptionDoesNotBreakScheduling() {
        sink = notice -> { throw new IllegalStateException("sink boom"); };
        setup(t -> ProgramResult.success("ok"));
        service.create(task("one", 0));
        tick();
        assertEquals(LoopTask.SUCCESS, store.get("s1", "one").lastStatus());
        assertFalse(store.get("s1", "one").enabled());
    }

    @Test
    void deletedSessionDoesNotNotify() {
        setup(t -> ProgramResult.success("ok"));
        service.create(task("one", 0));
        alive.set(false);
        tick();
        assertTrue(notices.isEmpty());
    }

    @Test
    void closedSessionDropsLateNotice() {
        var inbox = new ProgramInboxStore(false);
        sink = inbox;
        setup(t -> ProgramResult.success("ok"));
        service.create(task("one", 0));
        inbox.closeSession("s1");

        tick();

        assertTrue(inbox.list("s1", false).isEmpty(), "clear 后迟到通知必须丢弃");
    }

    @Test
    void userDisabledDuringRunDoesNotNotify() {
        setup(t -> {
            var cur = store.get("s1", "one");
            store.apply("s1", "one", c -> c.withSchedule(c.intervalMs(), 0, false, 1_000_000L));
            return ProgramResult.success("ok");
        });
        service.create(task("one", 0));

        tick();

        assertTrue(notices.isEmpty(), "运行中被用户停用：一次性任务也不得通知");
        assertFalse(store.get("s1", "one").enabled());
    }
}
