package com.jujin.harness.app.ops;

import com.jujin.harness.market.TimeUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** 工具降级率巡检：日志解析（含 gz）、阈值判定。 */
class ToolDegradationMonitorTest {

    private static final DateTimeFormatter TS =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    private static String line(LocalDateTime at, String tool, String status) {
        return at.format(TS) + " INFO [main] c.j.h.agent.tool.ToolRuntime - [tool-call] "
            + tool + " status=" + status + " elapsed=10ms\n";
    }

    @Test
    void parsesPlainAndGzLogsWithinWindow(@TempDir Path dir) throws Exception {
        var now = LocalDateTime.now(TimeUtils.CN_ZONE);
        var plain = line(now, "get_quote", "ok") + line(now, "get_quote", "degraded")
            + line(now, "get_fund_flow", "failed") + line(now, "screen_stocks", "legacy");
        Files.writeString(dir.resolve("harness-0.log"), plain, StandardCharsets.UTF_8);

        var gz = line(now, "get_signals", "degraded");
        try (var out = new GZIPOutputStream(Files.newOutputStream(dir.resolve("harness-1.log.gz")))) {
            out.write(gz.getBytes(StandardCharsets.UTF_8));
        }

        var stats = ToolDegradationMonitor.analyze(dir, now.minusHours(24));
        assertEquals(2, stats.get("get_quote").explicitCalls());
        assertEquals(1, stats.get("get_quote").degraded());
        assertEquals(1, stats.get("get_fund_flow").failed());
        assertEquals(1, stats.get("screen_stocks").legacy());
        assertEquals(1, stats.get("get_signals").degraded(), "gz 日志也要统计");
    }

    @Test
    void filtersOutOldLines(@TempDir Path dir) throws Exception {
        var now = LocalDateTime.now(TimeUtils.CN_ZONE);
        Files.writeString(dir.resolve("harness-0.log"),
            line(now.minusHours(30), "get_quote", "degraded"), StandardCharsets.UTF_8);
        assertTrue(ToolDegradationMonitor.analyze(dir, now.minusHours(24)).isEmpty());
    }

    @Test
    void alertsOnlyWhenRateAndSamplesExceedThreshold() {
        var stats = Map.of(
            "get_quote", new ToolDegradationMonitor.Stat(1, 2, 0, 0),      // 66.7%
            "get_fund_flow", new ToolDegradationMonitor.Stat(9, 1, 0, 0)); // 10%
        var alerts = ToolDegradationMonitor.alerts(stats, 3, 10);
        assertEquals(2, alerts.size());
        assertTrue(alerts.stream().anyMatch(a -> a.contains("get_quote")));
        // 样本不足
        assertEquals(0, ToolDegradationMonitor.alerts(stats, 100, 10).size());
        // 阈值不满足
        assertEquals(0, ToolDegradationMonitor.alerts(stats, 3, 80).size());
    }
}
