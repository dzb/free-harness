package com.jujin.harness.app.ops;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 分析层导出触发/状态/维护护栏闭环测试（Runner 为桩，不依赖 Python）。 */
class AnalyticsExportServiceTest {

    @TempDir
    Path tmp;

    @AfterEach
    void cleanup() {
        LeadershipGuardReset.reset();
        System.clearProperty("maintenance.drain.timeout.ms");
    }

    /** 测试收尾：确保维护模式退出（正常路径也幂等）。 */
    private static final class LeadershipGuardReset {
        static void reset() { MaintenanceGuard.exit(); }
    }

    private Path script() throws Exception {
        Path p = tmp.resolve("scripts/analytics_export.py");
        Files.createDirectories(p.getParent());
        Files.writeString(p, "# stub\n");
        return p;
    }

    private AnalyticsExportService service(AnalyticsExportService.Runner runner) throws Exception {
        return new AnalyticsExportService(
            tmp.resolve("analytics"), tmp.resolve("market.db"), tmp.resolve("outputs"),
            script(), "python3", 5000, null, runner);
    }

    private static void awaitState(AnalyticsExportService.Job job, String expected) throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            if (expected.equals(job.state())) return;
            Thread.sleep(10);
        }
        fail("等待任务状态超时: expected=" + expected + " actual=" + job.state());
    }

    @Test
    void triggerRunsSingleFlightAndCapturesCommand() throws Exception {
        var captured = new ArrayList<List<String>>();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var svc = service((cmd, timeout) -> {
            captured.add(cmd);
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new AnalyticsExportService.Result(0, "exported ok", false);
        });

        var job = svc.trigger(List.of("kline_daily", "factor_daily"));
        assertTrue(started.await(2, TimeUnit.SECONDS), "导出任务应启动");
        assertEquals("running", job.state());
        assertThrows(IllegalStateException.class,
            () -> svc.trigger(List.of("kline_daily")), "单飞：运行中重复触发应 409/冲突");
        assertEquals(1, MaintenanceGuard.inFlight(), "导出执行期间应持有维护护栏 lease");

        release.countDown();
        awaitState(job, "succeeded");
        assertEquals(0, job.toMap().get("exitCode"));
        assertEquals(0, MaintenanceGuard.inFlight(), "任务结束后 lease 必须释放");
        var cmd = captured.get(0);
        assertEquals("python3", cmd.get(0));
        assertTrue(cmd.contains("--db") && cmd.contains("--out") && cmd.contains("--outputs"));
        int di = cmd.indexOf("--datasets");
        assertTrue(di > 0);
        assertEquals("kline_daily,factor_daily", cmd.get(di + 1));

        var status = svc.status();
        assertNotNull(status.get("job"));
        @SuppressWarnings("unchecked")
        var jobMap = (java.util.Map<String, Object>) status.get("job");
        assertEquals(job.id(), jobMap.get("id"));
        assertEquals("succeeded", jobMap.get("state"));
    }

    @Test
    void maintenanceRejectsTriggerAndBlocksImportDrain() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var svc = service((cmd, timeout) -> {
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            return new AnalyticsExportService.Result(0, "ok", false);
        });
        var job = svc.trigger(List.of());
        assertTrue(started.await(2, TimeUnit.SECONDS));

        // 维护窗口开启会等待在途 lease 排空（短超时下应拒绝）
        System.setProperty("maintenance.drain.timeout.ms", "50");
        assertThrows(MaintenanceGuard.MaintenanceRejectedException.class,
            () -> MaintenanceGuard.enter("test-maintenance"));
        release.countDown();
        awaitState(job, "succeeded");

        // 维护已开启时触发导出 → 直接拒绝
        assertTrue(MaintenanceGuard.enter("test-maintenance"));
        try {
            assertThrows(MaintenanceGuard.MaintenanceRejectedException.class,
                () -> svc.trigger(List.of("kline_daily")));
        } finally {
            MaintenanceGuard.exit();
        }
    }

    @Test
    void runnerFailureIsReportedInJobStatus() throws Exception {
        var svc = service((cmd, timeout) -> new AnalyticsExportService.Result(2, "boom stderr", false));
        var job = svc.trigger(List.of("kline_daily"));
        awaitState(job, "failed");
        var m = job.toMap();
        assertEquals(2, m.get("exitCode"));
        assertTrue(String.valueOf(m.get("error")).contains("boom"));
        assertTrue(String.valueOf(m.get("outputTail")).contains("boom"));

        var timeoutSvc = service((cmd, timeout) -> new AnalyticsExportService.Result(-1, "", true));
        var tj = timeoutSvc.trigger(List.of());
        awaitState(tj, "failed");
        assertTrue(String.valueOf(tj.toMap().get("error")).contains("超时"));
    }

    @Test
    void exporterUnavailableWhenScriptMissing() {
        var missing = new AnalyticsExportService(
            tmp.resolve("analytics"), tmp.resolve("market.db"), tmp.resolve("outputs"),
            tmp.resolve("no-such-script.py"), "python3", 5000, null,
            (cmd, timeout) -> new AnalyticsExportService.Result(0, "", false));
        assertThrows(AnalyticsExportService.ExporterUnavailableException.class,
            () -> missing.trigger(List.of()));
    }

    @Test
    void statusReportsManifestSummaryAndInvalidManifest() throws Exception {
        var svc = service((cmd, timeout) -> new AnalyticsExportService.Result(0, "", false));
        Path root = tmp.resolve("analytics");
        Files.createDirectories(root);
        Files.writeString(root.resolve("manifest.json"), """
            {"format":"free-harness-analytics","layerVersion":1,
             "generatorVersion":"analytics-export-v1","generatedAt":"2026-12-20T00:00:00Z",
             "source":{"signals":{"klineLatest":"2026-12-04"}},
             "datasets":{"kline_daily":{"status":"complete","manifest":"_manifest/kline_daily.json",
               "rowCount":10,"partitionCount":1,"watermark":"2026-12-04","generatedAt":"2026-12-20T00:00:00Z"}}}
            """);
        var st = svc.status();
        @SuppressWarnings("unchecked")
        var manifest = (java.util.Map<String, Object>) st.get("manifest");
        assertEquals(true, manifest.get("exists"));
        assertEquals(true, manifest.get("valid"));
        assertEquals("free-harness-analytics", manifest.get("format"));
        assertEquals(1L, ((Number) manifest.get("layerVersion")).longValue());
        @SuppressWarnings("unchecked")
        var datasets = (java.util.Map<String, Object>) manifest.get("datasets");
        assertTrue(datasets.containsKey("kline_daily"));

        Files.writeString(root.resolve("manifest.json"), "{not-json");
        var bad = svc.status();
        @SuppressWarnings("unchecked")
        var badManifest = (java.util.Map<String, Object>) bad.get("manifest");
        assertEquals(true, badManifest.get("exists"));
        assertEquals(false, badManifest.get("valid"));
    }
}
