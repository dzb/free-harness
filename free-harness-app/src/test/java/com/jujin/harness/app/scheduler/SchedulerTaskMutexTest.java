package com.jujin.harness.app.scheduler;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 任务互斥（审计 F-2）：定时与手动 trigger 不得双跑同一任务。状态在 {@link SchedulerState} 实例（F3 收编后不再有静态表）。 */
class SchedulerTaskMutexTest {

    @Test
    void beginEndIsMutuallyExclusive() {
        var state = new SchedulerState();
        assertTrue(state.beginTask("t_unit"));
        assertFalse(state.beginTask("t_unit"), "在途时第二次 begin 必须失败");
        state.endTask("t_unit");
        assertTrue(state.beginTask("t_unit"), "释放后可再领取");
        state.endTask("t_unit");
    }

    @Test
    void differentTasksRunInParallel() {
        var state = new SchedulerState();
        assertTrue(state.beginTask("t_a"));
        assertTrue(state.beginTask("t_b"), "不同任务互不阻塞");
        state.endTask("t_a");
        state.endTask("t_b");
    }

    @Test
    void concurrentBegin_singleWinner() throws Exception {
        var state = new SchedulerState();
        int n = 6;
        var start = new CountDownLatch(1);
        var winners = new AtomicInteger();
        var ts = new Thread[n];
        for (int i = 0; i < n; i++) {
            ts[i] = Thread.ofVirtual().start(() -> {
                try { start.await(); } catch (InterruptedException ignored) { }
                if (state.beginTask("t_race")) {
                    winners.incrementAndGet();
                    try { Thread.sleep(30); } catch (InterruptedException ignored) { }
                    state.endTask("t_race");
                }
            });
        }
        start.countDown();
        for (var t : ts) t.join(10_000);
        assertEquals(1, winners.get(), "同任务并发只允许一个执行体");
    }

    /** F3：close 清互斥表——容器关闭后不再继承在途标记（重启/多容器不互染）。 */
    @Test
    void closeReleasesLeases() {
        var state = new SchedulerState();
        assertTrue(state.beginTask("t_close"));
        state.close();
        assertTrue(state.beginTask("t_close"), "close 后互斥表必须已清空");
    }
}
