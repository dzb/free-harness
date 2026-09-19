package com.jujin.harness.scheduler;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 任务互斥（审计 F-2）：定时与手动 trigger 不得双跑同一任务。 */
class SchedulerTaskMutexTest {

    @Test
    void beginEndIsMutuallyExclusive() {
        assertTrue(SchedulerModule.beginTask("t_unit"));
        assertFalse(SchedulerModule.beginTask("t_unit"), "在途时第二次 begin 必须失败");
        SchedulerModule.endTask("t_unit");
        assertTrue(SchedulerModule.beginTask("t_unit"), "释放后可再领取");
        SchedulerModule.endTask("t_unit");
    }

    @Test
    void differentTasksRunInParallel() {
        assertTrue(SchedulerModule.beginTask("t_a"));
        assertTrue(SchedulerModule.beginTask("t_b"), "不同任务互不阻塞");
        SchedulerModule.endTask("t_a");
        SchedulerModule.endTask("t_b");
    }

    @Test
    void concurrentBegin_singleWinner() throws Exception {
        int n = 6;
        var start = new CountDownLatch(1);
        var winners = new AtomicInteger();
        var ts = new Thread[n];
        for (int i = 0; i < n; i++) {
            ts[i] = Thread.ofVirtual().start(() -> {
                try { start.await(); } catch (InterruptedException ignored) { }
                if (SchedulerModule.beginTask("t_race")) {
                    winners.incrementAndGet();
                    try { Thread.sleep(30); } catch (InterruptedException ignored) { }
                    SchedulerModule.endTask("t_race");
                }
            });
        }
        start.countDown();
        for (var t : ts) t.join(10_000);
        assertEquals(1, winners.get(), "同任务并发只允许一个执行体");
    }
}
