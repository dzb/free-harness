package com.jujin.harness.market.minute;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** 分钟线输出数据集 Parquet 读取与输出清单新鲜度回退。 */
class MinuteStoreAnalyticsReadTest {

    @TempDir
    Path dir;

    private final String[] keys = {"harness.app.dir", "harness.data.dir", "harness.runtime.dir",
        "harness.config.dir", "harness.log.dir", "analytics.duckdb.enabled",
        "analytics.duckdb.dir", "analytics.duckdb.freshnessTtlSeconds"};

    private static String sha256(Path file) throws Exception {
        var md = MessageDigest.getInstance("SHA-256");
        try (var in = Files.newInputStream(file)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) md.update(buf, 0, n);
        }
        var sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static String sha256Text(String text) throws Exception {
        var md = MessageDigest.getInstance("SHA-256");
        var d = md.digest(text.getBytes(StandardCharsets.UTF_8));
        var sb = new StringBuilder();
        for (byte b : d) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static Map<String, Object> minuteFingerprint(Path minuteRoot) throws Exception {
        Pattern nameRe = Pattern.compile("\\d{4}-\\d{2}-\\d{2}\\.jsonl\\.gz$");
        Pattern dateRe = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})\\.jsonl\\.gz$");
        record F(String rel, long size, long mtime, String date) {}
        var files = new ArrayList<F>();
        try (var walk = Files.walk(minuteRoot, 4)) {
            for (Path p : walk.filter(Files::isRegularFile).toList()) {
                String name = p.getFileName().toString();
                if (!nameRe.matcher(name).matches()) continue;
                Path rel = minuteRoot.relativize(p);
                if (rel.getNameCount() != 3) continue;
                Matcher m = dateRe.matcher(name);
                files.add(new F(rel.toString().replace('\\', '/'), Files.size(p),
                    Files.getLastModifiedTime(p).to(TimeUnit.NANOSECONDS),
                    m.find() ? m.group(1) : null));
            }
        }
        files.sort(java.util.Comparator.comparing(F::rel));
        String latest = null;
        var lines = new ArrayList<String>();
        for (var f : files) {
            lines.add(f.rel() + "|" + f.size() + "|" + f.mtime());
            if (f.date() != null && (latest == null || f.date().compareTo(latest) > 0)) {
                latest = f.date();
            }
        }
        var fp = new LinkedHashMap<String, Object>();
        fp.put("rows", String.valueOf(files.size()));
        fp.put("watermark", latest);
        fp.put("extra", sha256Text(String.join("\n", lines)));
        return fp;
    }

    @Test
    void minuteStoreReadsParquetAndFallsBackWhenOutputsStale() throws Exception {
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        try {
            Path data = dir.resolve("data");
            Path app = dir.resolve("app");
            Path root = app.resolve("analytics/v1");
            System.setProperty("harness.app.dir", app.toString());
            System.setProperty("harness.data.dir", data.toString());
            System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
            System.setProperty("harness.config.dir", dir.resolve("config").toString());
            System.setProperty("harness.log.dir", dir.resolve("logs").toString());
            System.setProperty(DuckDbAnalyticsReader.ENABLED_PROP, "auto");
            System.setProperty(DuckDbAnalyticsReader.DIR_PROP, root.toString());
            System.setProperty("analytics.duckdb.freshnessTtlSeconds", "0");
            DuckDbAnalyticsReader.resetSharedCache();

            Path minuteRoot = data.resolve("store/minute");
            var store = new MinuteStore(minuteRoot);
            var day = LocalDate.of(2024, 1, 2);
            var bar = new MinuteBar(day, LocalTime.of(9, 30),
                new BigDecimal("10"), new BigDecimal("10.2"), new BigDecimal("9.9"),
                new BigDecimal("10.1"), 100L, 0.5);
            assertEquals(1, store.save("600519", MinutePeriod.M15, List.of(bar)));

            Path partDir = Files.createDirectories(root.resolve(
                "minute_bars/period=m15/year=2024"));
            Path part = partDir.resolve("part-00000.parquet");
            try (Connection c = DriverManager.getConnection("jdbc:duckdb:");
                 var st = c.createStatement()) {
                st.execute("CREATE TABLE mb(trade_date DATE, code VARCHAR, time VARCHAR,"
                    + " open DOUBLE, high DOUBLE, low DOUBLE, close DOUBLE,"
                    + " volume BIGINT, turnover_pct DOUBLE)");
                st.execute("INSERT INTO mb VALUES (DATE '2024-01-02','600519','09:30:00',"
                    + "99,99.5,98,99.2,999,1.5)");
                st.execute("COPY mb TO '" + part.toString().replace('\\', '/')
                    + "' (FORMAT PARQUET)");
            }
            var mdir = Files.createDirectories(root.resolve("_manifest"));
            var p = new LinkedHashMap<String, Object>();
            p.put("key", Map.of("period", "m15", "year", 2024));
            p.put("path", "minute_bars/period=m15/year=2024/part-00000.parquet");
            p.put("rows", 1);
            p.put("bytes", Files.size(part));
            p.put("sha256", sha256(part));
            var dm = new LinkedHashMap<String, Object>();
            dm.put("dataset", "minute_bars");
            dm.put("schemaVersion", 1);
            dm.put("generatorVersion", "test");
            dm.put("generatedAt", "2024-01-01T00:00:00Z");
            dm.put("status", "complete");
            dm.put("format", "parquet");
            dm.put("compression", "ZSTD");
            dm.put("partitionBy", List.of("period", "year"));
            dm.put("columns", List.of());
            dm.put("watermark", "2024-01-02");
            dm.put("partitionCount", 1);
            dm.put("rowCount", 1);
            dm.put("sizeBytes", Files.size(part));
            dm.put("partitions", List.of(p));
            dm.put("sourceFingerprint", minuteFingerprint(minuteRoot));
            Files.writeString(mdir.resolve("minute_bars.json"), JsonUtils.toJson(dm) + "\n",
                StandardCharsets.UTF_8);
            var global = new LinkedHashMap<String, Object>();
            global.put("format", "free-harness-analytics");
            global.put("layerVersion", 1);
            global.put("generatorVersion", "test");
            global.put("generatedAt", "2024-01-01T00:00:00Z");
            global.put("source", Map.of());
            global.put("datasets", Map.of("minute_bars", Map.of(
                "status", "complete", "manifest", "_manifest/minute_bars.json",
                "rowCount", 1, "partitionCount", 1, "watermark", "2024-01-02",
                "generatedAt", "2024-01-01T00:00:00Z")));
            Files.writeString(root.resolve("manifest.json"), JsonUtils.toJson(global) + "\n",
                StandardCharsets.UTF_8);

            var loaded = store.load("600519", MinutePeriod.M15, day);
            assertEquals(1, loaded.size());
            assertEquals(0, new BigDecimal("99.2").compareTo(loaded.get(0).close()),
                "应优先读 minute_bars Parquet");
            assertEquals(List.of(day), store.dates("600519", MinutePeriod.M15));

            // 新增分钟线源文件 → 清单变化 → stale → 回退 gz（10.1）
            var day2 = LocalDate.of(2024, 1, 3);
            store.save("600519", MinutePeriod.M15, List.of(new MinuteBar(day2,
                LocalTime.of(9, 30), new BigDecimal("11"), new BigDecimal("11"),
                new BigDecimal("11"), new BigDecimal("11"), 10L, 0.0)));
            var stale = store.load("600519", MinutePeriod.M15, day);
            assertEquals(1, stale.size());
            assertEquals(0, new BigDecimal("10.1").compareTo(stale.get(0).close()),
                "输出清单 stale 后应回退 gz 文件");

            // 恢复清单 → 重新命中 Parquet
            Files.delete(minuteRoot.resolve("m15/600519/2024-01-03.jsonl.gz"));
            var fresh = store.load("600519", MinutePeriod.M15, day);
            assertEquals(0, new BigDecimal("99.2").compareTo(fresh.get(0).close()));
        } finally {
            DuckDbAnalyticsReader.resetSharedCache();
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }
}
