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

    // ── 回测 / 采集互斥（2026-11-25 实测：采集持事务时回测查询被拒） ──

    @Test
    void collectionExcludesBacktestAndViceVersa() {
        assertTrue(BacktestGuard.beginCollection());
        assertTrue(BacktestGuard.isCollecting());
        assertFalse(BacktestGuard.begin(), "采集在跑时回测必须让路");
        assertFalse(BacktestGuard.beginCollection(), "采集 single-flight");
        BacktestGuard.endCollection();

        assertTrue(BacktestGuard.begin());
        assertFalse(BacktestGuard.beginCollection(), "回测在跑时采集必须让路");
        BacktestGuard.end();
    }

    @Test
    void backtestWaitsForCollectionToFinish() throws Exception {
        assertTrue(BacktestGuard.beginCollection());
        var started = new CountDownLatch(1);
        var gotLease = new java.util.concurrent.atomic.AtomicBoolean(false);
        var t = Thread.ofVirtual().start(() -> {
            started.countDown();
            gotLease.set(BacktestGuard.beginAfterCollection(java.time.Duration.ofSeconds(5)));
        });
        started.await();
        Thread.sleep(300);
        assertFalse(BacktestGuard.isRunning(), "等待期间不得抢到回测权");
        BacktestGuard.endCollection();
        t.join(5_000);
        assertTrue(gotLease.get(), "采集结束后回测应拿到执行权");
        BacktestGuard.end();
    }

    @Test
    void collectionWaitsForBacktestToFinish() throws Exception {
        assertTrue(BacktestGuard.begin());
        var started = new CountDownLatch(1);
        var gotLease = new java.util.concurrent.atomic.AtomicBoolean(false);
        var t = Thread.ofVirtual().start(() -> {
            started.countDown();
            gotLease.set(BacktestGuard.beginCollection(java.time.Duration.ofSeconds(5)));
        });
        started.await();
        Thread.sleep(300);
        assertFalse(BacktestGuard.isCollecting(), "等待期间采集不得开跑");
        BacktestGuard.end();
        t.join(5_000);
        assertTrue(gotLease.get(), "回测结束后采集应拿到执行权");
        BacktestGuard.endCollection();
    }

    @Test
    void pendingBacktestMakesCollectionYield() throws Exception {
        assertTrue(BacktestGuard.beginCollection());
        var t = Thread.ofVirtual().start(() ->
            BacktestGuard.beginAfterCollection(java.time.Duration.ofSeconds(5)));
        // 等回测进入等待态（pending）
        for (int i = 0; i < 40 && !BacktestGuard.isBacktestPending(); i++) Thread.sleep(25);
        assertTrue(BacktestGuard.isBacktestPending(), "回测等待期间应标记 pending");
        assertFalse(BacktestGuard.beginCollection(java.time.Duration.ofMillis(200)),
            "回测等待中采集应让路，而不是抢租约");
        BacktestGuard.endCollection();
        t.join(5_000);
        assertTrue(BacktestGuard.isRunning(), "采集释放后回测应拿到执行权");
        BacktestGuard.end();
    }

    @Test
    void awaitIdleTimesOutWhenBusy() {
        assertTrue(BacktestGuard.beginCollection());
        assertFalse(BacktestGuard.awaitCollectionIdle(java.time.Duration.ofMillis(100)));
        BacktestGuard.endCollection();
        assertTrue(BacktestGuard.awaitCollectionIdle(java.time.Duration.ofMillis(100)));

        assertTrue(BacktestGuard.begin());
        assertFalse(BacktestGuard.awaitBacktestIdle(java.time.Duration.ofMillis(100)));
        BacktestGuard.end();
        assertTrue(BacktestGuard.awaitBacktestIdle(java.time.Duration.ofMillis(100)));
    }
}
