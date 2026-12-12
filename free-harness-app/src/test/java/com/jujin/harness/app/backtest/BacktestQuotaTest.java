package com.jujin.harness.app.backtest;

import com.jujin.harness.kernel.BackgroundTaskMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.util.Map;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import com.jujin.harness.testkit.TestDbs;
import com.jujin.harness.market.store.BacktestRunRepository;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** 回测提交配额：拒绝/成功、Lease 释放、metrics 计数。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class BacktestQuotaTest {

    @AfterEach
    void cleanup() {
        System.clearProperty("background.backtest.concurrency");
        System.clearProperty("background.backtest.minIntervalMs");
        BackgroundTaskMetrics.reset();
    }

    private static BacktestRunService service(Path dir) {
        var db = TestDbs.tempSqlite(dir);
        var runStore = new BacktestRunRepository(db);
        return new BacktestRunService(null, null, null, null,
            new com.jujin.harness.backtest.plugin.StrategyPluginRegistry(
                () -> java.util.List.of()), runStore, null, null, 20);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> counters() {
        return (Map<String, Object>) BackgroundTaskMetrics.snapshot().get("backtest");
    }

    @Test
    void busyQuotaRejectsSubmitAndReleases(@TempDir Path dir) throws Exception {
        System.setProperty("background.backtest.concurrency", "1");
        System.setProperty("background.backtest.minIntervalMs", "0");
        BackgroundTaskMetrics.reset();
        var svc = service(dir);

        var held = svc.quota().tryAcquire();
        assertTrue(held.acquired());
        System.setProperty("background.backtest.minIntervalMs", "0");   // 构造后改无效，见下

        var ex = assertThrows(IllegalStateException.class,
            () -> svc.submit(Map.of("strategy", "momentum")));
        assertTrue(ex.getMessage().contains("回测"), ex.getMessage());
        assertEquals(1L, counters().get("rejected"));

        held.close();
        assertEquals(0L, counters().get("active"));
        svc.submit(Map.of("strategy", "momentum"));   // 释放后可提交
        await(() -> ((Number) counters().get("active")).longValue() == 0, "任务终态释放许可");
    }

    @Test
    void submittedJobCountsStartedAndTerminalMetrics(@TempDir Path dir) {
        System.setProperty("background.backtest.concurrency", "1");
        System.setProperty("background.backtest.minIntervalMs", "0");
        BackgroundTaskMetrics.reset();
        var svc = service(dir);

        var job = svc.submit(Map.of("strategy", "momentum"));
        assertNotNull(job.id());
        await(() -> {
            var c = counters();
            return ((Number) c.get("started")).longValue() >= 1
                && ((Number) c.get("active")).longValue() == 0;
        }, "job 启动并释放许可");
        var c = counters();
        assertEquals(1L, c.get("submitted"));
        assertEquals(1L, c.get("started"));
        assertTrue(((Number) c.get("failed")).longValue() >= 1,
            "空引擎执行失败应计 failed: " + c);
    }

    @Test
    void legacyRunJobReflectionPathStillExists() throws Exception {
        var m = BacktestRunService.class.getDeclaredMethod("runJob", String.class, Map.class);
        assertNotNull(m);
    }

    private static void await(BooleanSupplier cond, String what) {
        long end = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < end) {
            if (cond.getAsBoolean()) return;
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        fail(what + " — " + BackgroundTaskMetrics.snapshot());
    }
}
