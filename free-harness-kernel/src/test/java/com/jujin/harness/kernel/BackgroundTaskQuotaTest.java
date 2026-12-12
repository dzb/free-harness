package com.jujin.harness.kernel;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 后台任务配额：单飞、最小间隔、拒绝、Lease 幂等、metrics/reset。 */
class BackgroundTaskQuotaTest {

    @AfterEach
    void cleanup() { BackgroundTaskMetrics.reset(); }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> counters(String kind) {
        return (Map<String, Object>) BackgroundTaskMetrics.snapshot().get(kind);
    }

    @Test
    void singletonRejectsSecondAcquire() {
        var q = new BackgroundTaskQuota("backtest", 1, 0);
        var first = q.tryAcquire();
        assertTrue(first.acquired());
        var second = q.tryAcquire();
        assertFalse(second.acquired());
        assertEquals("busy", second.reason());

        var c = counters("backtest");
        assertEquals(1L, c.get("submitted"));
        assertEquals(1L, c.get("rejected"));
        assertEquals(1L, c.get("active"));

        first.close();
        assertEquals(0L, counters("backtest").get("active"));
    }

    @Test
    void minIntervalRejectsTooFastThenResetAllows() {
        var q = new BackgroundTaskQuota("backfill", 2, 60_000);
        var first = q.tryAcquire();
        first.close();

        var tooFast = q.tryAcquire();
        assertFalse(tooFast.acquired());
        assertEquals("too_fast", tooFast.reason());

        q.resetInterval();
        var ok = q.tryAcquire();
        assertTrue(ok.acquired());
        ok.close();
    }

    @Test
    void concurrentSubmissionsRespectMinInterval() throws Exception {
        var q = new BackgroundTaskQuota("backtest", 4, 60_000);
        var start = new java.util.concurrent.CountDownLatch(1);
        var acquired = new java.util.concurrent.atomic.AtomicInteger();
        var threads = new java.util.ArrayList<Thread>();
        for (int i = 0; i < 4; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                var lease = q.tryAcquire();
                if (lease.acquired()) acquired.incrementAndGet();
                lease.close();
            }));
        }
        start.countDown();
        for (var t : threads) t.join(2_000);
        assertEquals(1, acquired.get(), "并发提交也必须在最小间隔内只放行一个");
        assertEquals(3L, counters("backtest").get("rejected"));
    }

    @Test
    void leaseCloseIsIdempotent() {
        var q = new BackgroundTaskQuota("backtest", 1, 0);
        var lease = q.tryAcquire();
        lease.close();
        lease.close();
        lease.close();
        assertEquals(0L, counters("backtest").get("active"), "重复 close 不得把 active 减成负");
        assertEquals(1, q.availablePermits());
    }

    @Test
    void rejectedLeaseCloseIsNoop() {
        var q = new BackgroundTaskQuota("backtest", 1, 0);
        var held = q.tryAcquire();
        var rejected = q.tryAcquire();
        rejected.close();
        assertEquals(1L, counters("backtest").get("active"), "拒绝租约 close 不得释放他人许可");
        held.close();
    }

    @Test
    void metricsSnapshotAndReset() {
        var q = new BackgroundTaskQuota("backtest", 1, 0);
        q.tryAcquire().close();
        q.tryAcquire().close();
        var c = counters("backtest");
        assertEquals(2L, c.get("submitted"));
        assertEquals(0L, c.get("active"));

        BackgroundTaskMetrics.reset();
        assertTrue(BackgroundTaskMetrics.snapshot().isEmpty());
    }

    @Test
    void invalidConfigClamped() {
        var q = new BackgroundTaskQuota("backtest", 0, -5);
        assertEquals(1, q.concurrency());
        assertEquals(0, q.minIntervalMs());
        assertTrue(q.tryAcquire().acquired());
    }
}
