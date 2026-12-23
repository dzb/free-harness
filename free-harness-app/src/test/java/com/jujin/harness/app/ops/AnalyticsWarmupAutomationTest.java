package com.jujin.harness.app.ops;

import com.jujin.freeway.db.Database;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.harness.testkit.TestDbs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** 按需预热：manifest 缺失 -> 全量异步导出；stale -> 只导出 stale 数据集；不阻塞调用线程。 */
class AnalyticsWarmupAutomationTest {

    @TempDir
    Path tmp;

    private static final String[] PROPS = {
        DuckDbAnalyticsReader.ENABLED_PROP, DuckDbAnalyticsReader.DIR_PROP,
        AnalyticsExportService.AUTOMATION_PROP, AnalyticsExportService.CHECK_TTL_PROP,
        AnalyticsExportService.FAILURE_BACKOFF_PROP
    };

    @AfterEach
    void cleanup() {
        DuckDbAnalyticsReader.resetSharedCache();
        MaintenanceGuard.exit();
    }

    private Map<String, String> saveProps() {
        var old = new HashMap<String, String>();
        for (String k : PROPS) old.put(k, System.getProperty(k));
        return old;
    }

    private void restoreProps(Map<String, String> old) {
        for (var e : old.entrySet()) {
            if (e.getValue() == null) System.clearProperty(e.getKey());
            else System.setProperty(e.getKey(), e.getValue());
        }
    }

    private Path script() throws Exception {
        Path p = tmp.resolve("scripts/analytics_export.py");
        Files.createDirectories(p.getParent());
        Files.writeString(p, "# stub\n");
        return p;
    }

    private static void awaitState(AnalyticsExportService.Job job, String expected)
            throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            if (expected.equals(job.state())) return;
            Thread.sleep(10);
        }
        fail("等待任务状态超时: expected=" + expected + " actual=" + job.state());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> awaitJobDone(AnalyticsExportService svc) throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < deadline) {
            var job = (Map<String, Object>) svc.status().get("job");
            if (job != null && !"running".equals(job.get("state"))) return job;
            Thread.sleep(10);
        }
        fail("等待按需导出任务完成超时");
        return null;
    }

    @Test
    @SuppressWarnings("unchecked")
    void missingManifestTriggersFullExportAsynchronously() throws Exception {
        var old = saveProps();
        try {
            Path analytics = tmp.resolve("analytics/v1");
            System.setProperty(DuckDbAnalyticsReader.ENABLED_PROP, "auto");
            System.setProperty(DuckDbAnalyticsReader.DIR_PROP, analytics.toString());
            System.setProperty(AnalyticsExportService.AUTOMATION_PROP, "true");
            System.setProperty(AnalyticsExportService.CHECK_TTL_PROP, "0");
            DuckDbAnalyticsReader.resetSharedCache();

            var started = new CountDownLatch(1);
            var captured = new AtomicReference<List<String>>();
            AnalyticsExportService.Runner runner = (cmd, timeout) -> {
                captured.set(List.copyOf(cmd));
                started.countDown();
                return new AnalyticsExportService.Result(0, "exported", false);
            };
            var svc = new AnalyticsExportService(analytics, tmp.resolve("market.db"),
                tmp.resolve("outputs"), script(), "python3", 5000, null, runner);

            svc.ensureAnalyticsReady("unit-test");
            assertTrue(started.await(2, TimeUnit.SECONDS), "按需检查应启动导出");
            var cmd = captured.get();
            assertFalse(cmd.contains("--datasets"), "manifest 缺失应触发全量导出");
            assertTrue(cmd.contains("--db") && cmd.contains("--out") && cmd.contains("--outputs"));

            var job = awaitJobDone(svc);
            assertEquals("succeeded", job.get("state"));
            var automation = (Map<String, Object>) svc.status().get("automation");
            assertEquals("manifest-missing", automation.get("lastEnsureOutcome"));
            assertEquals("unit-test", automation.get("lastEnsureReason"));
            assertEquals("unit-test", automation.get("lastTriggerReason"));
            assertNotNull(automation.get("lastTriggerAt"));
            assertNotNull(automation.get("lastSuccessAt"));
        } finally {
            restoreProps(old);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void terminalJobStateNeverVisibleBeforeSuccessTimestamp() throws Exception {
        var old = saveProps();
        try {
            System.setProperty(DuckDbAnalyticsReader.ENABLED_PROP, "auto");
            System.setProperty(AnalyticsExportService.AUTOMATION_PROP, "true");
            System.setProperty(AnalyticsExportService.CHECK_TTL_PROP, "0");
            for (int i = 0; i < 40; i++) {
                Path analytics = tmp.resolve("analytics-race-" + i + "/v1");
                System.setProperty(DuckDbAnalyticsReader.DIR_PROP, analytics.toString());
                DuckDbAnalyticsReader.resetSharedCache();
                var started = new CountDownLatch(1);
                AnalyticsExportService.Runner runner = (cmd, timeout) -> {
                    started.countDown();
                    return new AnalyticsExportService.Result(0, "exported", false);
                };
                var svc = new AnalyticsExportService(analytics, tmp.resolve("market.db"),
                    tmp.resolve("outputs"), script(), "python3", 5000, null, runner);
                svc.ensureAnalyticsReady("race-" + i);
                assertTrue(started.await(2, TimeUnit.SECONDS), "按需检查应启动导出");
                var job = awaitJobDone(svc);
                assertEquals("succeeded", job.get("state"));
                var automation = (Map<String, Object>) svc.status().get("automation");
                assertNotNull(automation.get("lastSuccessAt"),
                    "状态已 succeeded 时必须已经能看到 lastSuccessAt（iteration " + i + "）");
            }
        } finally {
            restoreProps(old);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void staleDatasetTriggersOnlyThatDataset() throws Exception {
        var old = saveProps();
        Database db = null;
        try {
            Path analytics = tmp.resolve("analytics/v1");
            System.setProperty(DuckDbAnalyticsReader.ENABLED_PROP, "auto");
            System.setProperty(DuckDbAnalyticsReader.DIR_PROP, analytics.toString());
            System.setProperty(AnalyticsExportService.AUTOMATION_PROP, "true");
            System.setProperty(AnalyticsExportService.CHECK_TTL_PROP, "0");
            DuckDbAnalyticsReader.resetSharedCache();

            db = TestDbs.tempSqlite(tmp);
            db.execute("CREATE TABLE kline_daily (trade_date DATE)");
            Files.createDirectories(analytics.resolve("_manifest"));
            Files.writeString(analytics.resolve("manifest.json"), """
                {"format":"free-harness-analytics","layerVersion":1,
                 "generatorVersion":"analytics-export-v1","generatedAt":"2026-12-20T00:00:00Z",
                 "datasets":{"kline_daily":{"status":"complete",
                   "manifest":"_manifest/kline_daily.json","rowCount":0,"partitionCount":0}}}
                """);
            Files.writeString(analytics.resolve("_manifest/kline_daily.json"), """
                {"dataset":"kline_daily","status":"complete","schemaVersion":1,
                 "format":"parquet","partitions":[],"partitionCount":0,"rowCount":0,
                 "sourceFingerprint":{"rows":"1","watermark":"2024-01-03","extra":null}}
                """);

            var started = new CountDownLatch(1);
            var captured = new AtomicReference<List<String>>();
            AnalyticsExportService.Runner runner = (cmd, timeout) -> {
                captured.set(List.copyOf(cmd));
                started.countDown();
                return new AnalyticsExportService.Result(0, "exported", false);
            };
            var svc = new AnalyticsExportService(analytics, tmp.resolve("market.db"),
                tmp.resolve("outputs"), script(), "python3", 5000, db, runner);

            svc.ensureAnalyticsReady("unit-stale");
            assertTrue(started.await(2, TimeUnit.SECONDS), "stale 应触发导出");
            var cmd = captured.get();
            int di = cmd.indexOf("--datasets");
            assertTrue(di > 0, "stale 应只导出 stale 数据集: " + cmd);
            assertEquals("kline_daily", cmd.get(di + 1));

            var automation = (Map<String, Object>) svc.status().get("automation");
            assertEquals("stale:kline_daily", automation.get("lastEnsureOutcome"));
        } finally {
            DuckDbAnalyticsReader.resetSharedCache();
            if (db != null) db.close();
            restoreProps(old);
        }
    }

    @Test
    void disabledAutomationDoesNotTriggerAnyExport() throws Exception {
        var old = saveProps();
        try {
            Path analytics = tmp.resolve("analytics/v1");
            System.setProperty(DuckDbAnalyticsReader.ENABLED_PROP, "auto");
            System.setProperty(DuckDbAnalyticsReader.DIR_PROP, analytics.toString());
            System.setProperty(AnalyticsExportService.AUTOMATION_PROP, "false");
            DuckDbAnalyticsReader.resetSharedCache();

            var calls = new AtomicInteger();
            AnalyticsExportService.Runner runner = (cmd, timeout) -> {
                calls.incrementAndGet();
                return new AnalyticsExportService.Result(0, "", false);
            };
            var svc = new AnalyticsExportService(analytics, tmp.resolve("market.db"),
                tmp.resolve("outputs"), script(), "python3", 5000, null, runner);
            svc.ensureAnalyticsReady("unit-disabled");
            Thread.sleep(150);
            assertEquals(0, calls.get());
            @SuppressWarnings("unchecked")
            var automation = (Map<String, Object>) svc.status().get("automation");
            assertEquals(false, automation.get("enabled"));
        } finally {
            restoreProps(old);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void unknownDatasetManifestTriggersRepairExport() throws Exception {
        var old = saveProps();
        try {
            Path analytics = tmp.resolve("analytics-unknown");
            System.setProperty(DuckDbAnalyticsReader.ENABLED_PROP, "auto");
            System.setProperty(DuckDbAnalyticsReader.DIR_PROP, analytics.toString());
            System.setProperty(AnalyticsExportService.AUTOMATION_PROP, "true");
            System.setProperty(AnalyticsExportService.CHECK_TTL_PROP, "0");
            DuckDbAnalyticsReader.resetSharedCache();
            Files.createDirectories(analytics.resolve("_manifest"));
            Files.writeString(analytics.resolve("manifest.json"), """
                {"format":"free-harness-analytics","layerVersion":1,
                 "generatorVersion":"test","generatedAt":"2024-01-01T00:00:00Z",
                 "datasets":{"kline_daily":{"status":"partial"}}}
                """);
            var started = new CountDownLatch(1);
            var captured = new AtomicReference<List<String>>();
            AnalyticsExportService.Runner runner = (cmd, timeout) -> {
                captured.set(List.copyOf(cmd));
                started.countDown();
                return new AnalyticsExportService.Result(0, "exported", false);
            };
            var svc = new AnalyticsExportService(analytics, tmp.resolve("market.db"),
                tmp.resolve("outputs"), script(), "python3", 5000, null, runner);
            svc.ensureAnalyticsReady("unit-unknown");
            assertTrue(started.await(2, TimeUnit.SECONDS), "unknown dataset manifest should trigger repair");
            int di = captured.get().indexOf("--datasets");
            assertTrue(di > 0);
            assertEquals("kline_daily", captured.get().get(di + 1));
        } finally {
            DuckDbAnalyticsReader.resetSharedCache();
            restoreProps(old);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void preflightFailureHonorsFailureBackoff() throws Exception {
        var old = saveProps();
        try {
            Path analytics = tmp.resolve("analytics-backoff");
            System.setProperty(DuckDbAnalyticsReader.ENABLED_PROP, "auto");
            System.setProperty(DuckDbAnalyticsReader.DIR_PROP, analytics.toString());
            System.setProperty(AnalyticsExportService.AUTOMATION_PROP, "true");
            System.setProperty(AnalyticsExportService.CHECK_TTL_PROP, "0");
            System.setProperty(AnalyticsExportService.FAILURE_BACKOFF_PROP, "300");
            DuckDbAnalyticsReader.resetSharedCache();
            var missingScript = tmp.resolve("missing-analytics-export.py");
            var svc = new AnalyticsExportService(analytics, tmp.resolve("market.db"),
                tmp.resolve("outputs"), missingScript, "python3", 5000, null,
                (cmd, timeout) -> new AnalyticsExportService.Result(0, "", false));
            svc.ensureAnalyticsReady("first");
            var automation = (Map<String, Object>) svc.status().get("automation");
            String outcome = String.valueOf(automation.get("lastEnsureOutcome"));
            assertTrue(outcome.startsWith("error:"), outcome);
            assertNotNull(automation.get("lastFailureAt"));
            svc.ensureAnalyticsReady("second");
            automation = (Map<String, Object>) svc.status().get("automation");
            assertEquals("first", automation.get("lastEnsureReason"),
                "failure backoff must suppress a second probe before retrying missing script");
        } finally {
            restoreProps(old);
        }
    }

    @Test
    void productionConstructorUsesReaderAnalyticsDirOverride() {
        var old = saveProps();
        try {
            Path analytics = tmp.resolve("analytics-override");
            System.setProperty(DuckDbAnalyticsReader.ENABLED_PROP, "auto");
            System.setProperty(DuckDbAnalyticsReader.DIR_PROP, analytics.toString());
            DuckDbAnalyticsReader.resetSharedCache();
            var svc = new AnalyticsExportService(null);
            assertEquals(analytics.toAbsolutePath().normalize(),
                Path.of(String.valueOf(svc.status().get("analyticsDir"))).toAbsolutePath().normalize(),
                "warmup/export/status must share the reader's analytics.duckdb.dir");
        } finally {
            DuckDbAnalyticsReader.resetSharedCache();
            restoreProps(old);
        }
    }
}
