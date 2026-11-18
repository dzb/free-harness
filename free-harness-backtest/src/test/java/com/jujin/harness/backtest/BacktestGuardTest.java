package com.jujin.harness.backtest;
import com.jujin.harness.backtest.guard.BacktestGuard;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 回测 single-flight（审计 F-5）：并发回测互相污染共享状态，撞车必须拒绝。 */
class BacktestGuardTest {

    @Test
    void beginEndLifecycle() {
        assertTrue(BacktestGuard.begin());
        assertTrue(BacktestGuard.isRunning());
        assertFalse(BacktestGuard.begin(), "在途期间第二次 begin 必须失败");
        BacktestGuard.end();
        assertFalse(BacktestGuard.isRunning());
        assertTrue(BacktestGuard.begin(), "释放后可再领取");
        BacktestGuard.end();
    }

    @Test
    void concurrentBegin_singleWinner() throws Exception {
        int n = 5;
        var start = new CountDownLatch(1);
        var winners = new AtomicInteger();
        var ts = new Thread[n];
        for (int i = 0; i < n; i++) {
            ts[i] = Thread.ofVirtual().start(() -> {
                try { start.await(); } catch (InterruptedException ignored) { }
                if (BacktestGuard.begin()) winners.incrementAndGet();
            });
        }
        start.countDown();
        for (var t : ts) t.join(5_000);
        assertEquals(1, winners.get());
        BacktestGuard.end();
    }
}
