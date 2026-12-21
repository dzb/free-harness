package com.jujin.harness.strategy.adapter;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.strategy.Factor;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.strategy.FactorPanel;
import com.jujin.harness.strategy.FactorPanelStore;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.market.store.FundamentalsStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** 输出型数据集（factor_panel / score_cache）新鲜度校验与 Parquet 读取切换。 */
class AnalyticsOutputReadTest {

    @TempDir
    Path dir;

    private final String[] keys = {"harness.app.dir", "harness.data.dir", "harness.runtime.dir",
        "harness.config.dir", "harness.log.dir", "analytics.duckdb.enabled",
        "analytics.duckdb.dir", "analytics.duckdb.freshnessTtlSeconds"};

    private static final Pattern PANEL_NAME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}\\.jsonl\\.gz$");
    private static final Pattern PANEL_DATE = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})\\.jsonl\\.gz$");
    private static final Pattern SCORE_NAME =
        Pattern.compile(".+_v\\d+_.+_\\d{4}-\\d{2}-\\d{2}\\.jsonl$");
    private static final Pattern SCORE_DATE = Pattern.compile("_(\\d{4}-\\d{2}-\\d{2})\\.jsonl$");

    private static String sha256Hex(Path file) throws Exception {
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

    private static Map<String, Object> outputFingerprint(Path outputs, String dataset) throws Exception {
        Path base = outputs.resolve(dataset.equals("factor_panel") ? "factor-panel" : "score-cache");
        boolean panel = dataset.equals("factor_panel");
        record F(String rel, long size, long mtime, String date) {}
        var files = new ArrayList<F>();
        if (panel) {
            try (var walk = Files.walk(base, 5)) {
                for (Path p : walk.filter(Files::isRegularFile).toList()) {
                    String name = p.getFileName().toString();
                    if (!PANEL_NAME.matcher(name).matches()) continue;
                    Path rel = base.relativize(p);
                    if (rel.getNameCount() != 4) continue;
                    Matcher m = PANEL_DATE.matcher(name);
                    files.add(new F(rel.toString().replace('\\', '/'), Files.size(p),
                        Files.getLastModifiedTime(p).to(TimeUnit.NANOSECONDS),
                        m.find() ? m.group(1) : null));
                }
            }
        } else {
            try (var list = Files.list(base)) {
                for (Path p : list.filter(Files::isRegularFile).toList()) {
                    String name = p.getFileName().toString();
                    if (!SCORE_NAME.matcher(name).matches()) continue;
                    Matcher m = SCORE_DATE.matcher(name);
                    files.add(new F(name, Files.size(p),
                        Files.getLastModifiedTime(p).to(TimeUnit.NANOSECONDS),
                        m.find() ? m.group(1) : null));
                }
            }
        }
        files.sort(Comparator.comparing(F::rel));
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

    private void writeDatasetManifest(Path root, String dataset, String partitionPath,
                                      Map<String, Object> partitionKey, Map<String, Object> sourceFp,
                                      String watermark) throws Exception {
        Path mdir = Files.createDirectories(root.resolve("_manifest"));
        Path part = root.resolve(partitionPath);
        var p = new LinkedHashMap<String, Object>();
        p.put("key", partitionKey);
        p.put("path", partitionPath);
        p.put("rows", 1);
        p.put("bytes", Files.size(part));
        p.put("sha256", sha256Hex(part));
        var dm = new LinkedHashMap<String, Object>();
        dm.put("dataset", dataset);
        dm.put("schemaVersion", 1);
        dm.put("generatorVersion", "test");
        dm.put("generatedAt", "2024-01-01T00:00:00Z");
        dm.put("status", "complete");
        dm.put("format", "parquet");
        dm.put("compression", "ZSTD");
        dm.put("partitionBy", new ArrayList<>(partitionKey.keySet()));
        dm.put("columns", List.of());
        dm.put("watermark", watermark);
        dm.put("partitionCount", 1);
        dm.put("rowCount", 1);
        dm.put("sizeBytes", Files.size(part));
        dm.put("partitions", List.of(p));
        dm.put("sourceFingerprint", sourceFp);
        Files.writeString(mdir.resolve(dataset + ".json"), JsonUtils.toJson(dm) + "\n",
            StandardCharsets.UTF_8);
    }

    private void writeGlobalManifest(Path root, Map<String, Map<String, Object>> entries) throws Exception {
        var datasets = new LinkedHashMap<String, Object>();
        for (var e : entries.entrySet()) {
            var item = new LinkedHashMap<String, Object>();
            item.put("status", "complete");
            item.put("manifest", "_manifest/" + e.getKey() + ".json");
            item.put("rowCount", 1);
            item.put("partitionCount", 1);
            item.put("watermark", e.getValue().get("watermark"));
            item.put("generatedAt", "2024-01-01T00:00:00Z");
            datasets.put(e.getKey(), item);
        }
        var global = new LinkedHashMap<String, Object>();
        global.put("format", "free-harness-analytics");
        global.put("layerVersion", 1);
        global.put("generatorVersion", "test");
        global.put("generatedAt", "2024-01-01T00:00:00Z");
        global.put("source", Map.of());
        global.put("datasets", datasets);
        Files.writeString(root.resolve("manifest.json"), JsonUtils.toJson(global) + "\n",
            StandardCharsets.UTF_8);
    }

    private static Map<String, Object> customPanelFingerprint(Path data) throws Exception {
        Path base = data.resolve("factors/values/panels");
        record F(String rel, long size, long mtime, String date) {}
        var files = new ArrayList<F>();
        try (var list = Files.list(base)) {
            for (Path keyDir : list.filter(Files::isDirectory).toList()) {
                String key = keyDir.getFileName().toString();
                if (!key.matches("[0-9a-f]{64}")) continue;
                try (var fs = Files.list(keyDir)) {
                    for (Path p : fs.filter(Files::isRegularFile).toList()) {
                        String name = p.getFileName().toString();
                        Matcher m = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})\\.json$").matcher(name);
                        if (!m.find()) continue;
                        files.add(new F(key + "/" + name, Files.size(p),
                            Files.getLastModifiedTime(p).to(TimeUnit.NANOSECONDS), m.group(1)));
                    }
                }
            }
        }
        files.sort(Comparator.comparing(F::rel));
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

    private void applyProps(Path app, Path data, Path root) {
        System.setProperty("harness.app.dir", app.toString());
        System.setProperty("harness.data.dir", data.toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        System.setProperty(DuckDbAnalyticsReader.ENABLED_PROP, "auto");
        System.setProperty(DuckDbAnalyticsReader.DIR_PROP, root.toString());
        System.setProperty("analytics.duckdb.freshnessTtlSeconds", "0");
    }

    @Test
    void factorPanelStorePrefersParquetAndFallsBackWhenOutputsStale() throws Exception {
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        try {
            Path app = dir.resolve("app");
            Path data = dir.resolve("data");
            Path root = app.resolve("analytics/v1");
            Path panelRoot = data.resolve("outputs/factor-panel");
            applyProps(app, data, root);
            DuckDbAnalyticsReader.resetSharedCache();

            // 源 JSONL.gz + marker（保存 FactorPanelStore 自身生成）
            var store = new FactorPanelStore(panelRoot, "r1", true);
            var row = new FactorPanel.Row("600519", Map.of(Factor.ROE, 1.0, Factor.PB, 1.5),
                true, false, false, true, true, true, 1.2, LocalDate.of(2023, 12, 1), "");
            assertTrue(store.save(new FactorPanel("v9", 90, LocalDate.of(2024, 1, 2), "r1",
                Map.of("600519", row), "univ-fp")));
            Path panelDir = Files.createDirectories(root.resolve(
                "factor_panel/panel_version=v9/lag=lag90/revision=r1/year=2024"));
            Path part = panelDir.resolve("part-00000.parquet");
            try (Connection c = DriverManager.getConnection("jdbc:duckdb:");
                 var st = c.createStatement()) {
                st.execute("CREATE TABLE fp(trade_date DATE, code VARCHAR, lq BOOLEAN, st BOOLEAN,"
                    + " bse BOOLEAN, vg BOOLEAN, mg BOOLEAN, m20v BOOLEAN, m20 DOUBLE,"
                    + " m20s DATE, growthReason VARCHAR,"
                    + " factors STRUCT(ROE DOUBLE, PB DOUBLE))");
                st.execute("INSERT INTO fp VALUES (DATE '2024-01-02','600519',true,false,false,"
                    + "true,true,true,1.2,DATE '2023-12-01','', struct_pack(ROE:=2.0, PB:=2.5))");
                st.execute("COPY fp TO '" + part.toString().replace('\\', '/')
                    + "' (FORMAT PARQUET)");
            }
            var fp = outputFingerprint(data.resolve("outputs"), "factor_panel");
            writeDatasetManifest(root, "factor_panel",
                "factor_panel/panel_version=v9/lag=lag90/revision=r1/year=2024/part-00000.parquet",
                Map.of("panel_version", "v9", "lag", "lag90", "revision", "r1", "year", 2024),
                fp, "2024-01-02");
            writeGlobalManifest(root, Map.of("factor_panel", Map.of("watermark", "2024-01-02")));

            assertTrue(store.exists(LocalDate.of(2024, 1, 2), 90, "univ-fp"));
            var loaded = store.load(LocalDate.of(2024, 1, 2), 90, "univ-fp").orElseThrow();
            assertEquals("univ-fp", loaded.universeFingerprint());
            assertEquals(2.0, loaded.rows().get("600519").factors().get(Factor.ROE), 1e-9,
                "应优先读 Parquet 面板（2.0 而非源 JSONL.gz 的 1.0）");

            // 输出目录新增文件 → inventory 变化 → auto stale → 回退原 JSONL.gz（1.0）
            Path extra = panelRoot.resolve("v9/lag90/r1/2024-01-03.jsonl.gz");
            Files.write(extra, new byte[]{1, 2, 3});
            var stale = store.load(LocalDate.of(2024, 1, 2), 90, "univ-fp").orElseThrow();
            assertEquals(1.0, stale.rows().get("600519").factors().get(Factor.ROE), 1e-9,
                "输出清单变化判定 stale 后应回退 JSONL.gz");

            // 恢复输出目录 → 重新命中 Parquet
            Files.delete(extra);
            var fresh = store.load(LocalDate.of(2024, 1, 2), 90, "univ-fp").orElseThrow();
            assertEquals(2.0, fresh.rows().get("600519").factors().get(Factor.ROE), 1e-9);

            // 新鲜度报告能识别输出数据集 state
            var report = DuckDbAnalyticsReader.fromEnvironment().freshnessReport();
            @SuppressWarnings("unchecked")
            var item = (Map<String, Object>) report.get("factor_panel");
            assertEquals("fresh", item.get("state"));
        } finally {
            DuckDbAnalyticsReader.resetSharedCache();
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }

    @Test
    void scoringSignalProviderReadsScoreCacheParquetAndHonorsFreshness() throws Exception {
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        try {
            Path app = dir.resolve("app");
            Path data = dir.resolve("data");
            Path root = app.resolve("analytics/v1");
            applyProps(app, data, root);
            DuckDbAnalyticsReader.resetSharedCache();

            Path scoreDir = Files.createDirectories(data.resolve("outputs/score-cache"));
            Path src = scoreDir.resolve(
                "aigu2_v19_prof123_cal_rev_uU_taxT_lag90_2024-01-02.jsonl");
            Files.writeString(src, "{\"code\":\"600519\",\"techScore\":11}\n",
                StandardCharsets.UTF_8);

            Path partDir = Files.createDirectories(root.resolve(
                "score_cache/strategy_id=aigu2/cache_version=v19/profile_fp=prof123/"
                    + "cache_variant=cal_rev_uU_taxT_lag90/year=2024"));
            Path part = partDir.resolve("part-00000.parquet");
            try (Connection c = DriverManager.getConnection("jdbc:duckdb:");
                 var st = c.createStatement()) {
                st.execute("CREATE TABLE sc(trade_date DATE, code VARCHAR, name VARCHAR,"
                    + " industry VARCHAR, techScore DOUBLE, fundamentalScore DOUBLE,"
                    + " sentimentScore DOUBLE, flowScore DOUBLE, valueScore DOUBLE,"
                    + " momentumScore DOUBLE, garpScore DOUBLE, valuationScore DOUBLE,"
                    + " roadmapStage DOUBLE, aiguScore DOUBLE, entryTimingScore DOUBLE,"
                    + " valuationFactorsJson VARCHAR, scoreCoverageJson VARCHAR,"
                    + " missingFactorsJson VARCHAR, factorContributionsJson VARCHAR)");
                st.execute("INSERT INTO sc VALUES (DATE '2024-01-02','600519','贵州茅台','白酒',"
                    + "88,80,70,60,50,40,30,20,10,91,77,"
                    + "'{\"PE\":12.5}','{\"aigu2\":0.9}','{\"aigu2\":[\"ROE\"]}',"
                    + "'{\"aigu2\":{\"ROE\":0.2}}')");
                st.execute("COPY sc TO '" + part.toString().replace('\\', '/')
                    + "' (FORMAT PARQUET)");
            }
            var fp = outputFingerprint(data.resolve("outputs"), "score_cache");
            writeDatasetManifest(root, "score_cache",
                "score_cache/strategy_id=aigu2/cache_version=v19/profile_fp=prof123/"
                    + "cache_variant=cal_rev_uU_taxT_lag90/year=2024/part-00000.parquet",
                Map.of("strategy_id", "aigu2", "cache_version", "v19",
                    "profile_fp", "prof123", "cache_variant", "cal_rev_uU_taxT_lag90",
                    "year", 2024),
                fp, "2024-01-02");
            writeGlobalManifest(root, Map.of("score_cache", Map.of("watermark", "2024-01-02")));

            List<StockScore> rows = ScoringSignalProvider.loadScoreCacheFromAnalytics(
                "aigu2", "v19", "prof123", "cal_rev_uU_taxT_lag90",
                LocalDate.of(2024, 1, 2));
            assertNotNull(rows);
            assertEquals(1, rows.size());
            var score = rows.get(0);
            assertEquals("600519", score.code());
            assertEquals("贵州茅台", score.name());
            assertEquals(88.0, score.techScore(), 1e-9);
            assertEquals(91.0, score.aiguScore(), 1e-9);
            assertEquals(77.0, score.entryTimingScore(), 1e-9);
            assertEquals(12.5, score.valuationFactors().get(Factor.PE), 1e-9);
            assertEquals(0.9, score.scoreCoverage().get("aigu2"), 1e-9);
            assertEquals(List.of("ROE"), score.missingFactors().get("aigu2"));
            assertEquals(0.2, score.factorContributions().get("aigu2").get("ROE"), 1e-9);

            // 输出清单变化 → stale → helper 返回 null（ScoringSignalProvider 回退 JSONL）
            Path extra = scoreDir.resolve(
                "aigu2_v19_prof123_cal_rev_uU_taxT_lag90_2024-01-03.jsonl");
            Files.writeString(extra, "{}\n", StandardCharsets.UTF_8);
            assertNull(ScoringSignalProvider.loadScoreCacheFromAnalytics(
                "aigu2", "v19", "prof123", "cal_rev_uU_taxT_lag90",
                LocalDate.of(2024, 1, 2)), "输出清单变化应判定 stale 并回退文件路径");
            Files.delete(extra);
            assertNotNull(ScoringSignalProvider.loadScoreCacheFromAnalytics(
                "aigu2", "v19", "prof123", "cal_rev_uU_taxT_lag90",
                LocalDate.of(2024, 1, 2)));
        } finally {
            DuckDbAnalyticsReader.resetSharedCache();
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }

    @Test
    void customFactorPanelStoreReadsParquetAndFallsBackWhenOutputsStale() throws Exception {
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        try {
            Path app = dir.resolve("app");
            Path data = dir.resolve("data");
            Path root = app.resolve("analytics/v1");
            applyProps(app, data, root);
            DuckDbAnalyticsReader.resetSharedCache();

            Path panels = data.resolve("factors/values/panels");
            var store = new CustomFactorPanelStore(panels, null, () -> "r1");
            var key = new CustomFactorPanelStore.PanelKey(
                "custom:fa@1", 1, "src", 1, 1, "ph", "CN", "r1");
            store.write(key, "2024-01-02", Map.of("600519", 1.0));
            String keyHash;
            try (var list = Files.list(panels)) {
                keyHash = list.filter(Files::isDirectory).findFirst().orElseThrow()
                    .getFileName().toString();
            }
            Path partDir = Files.createDirectories(root.resolve(
                "custom_factor_panel/panel_key=" + keyHash + "/year=2024"));
            Path part = partDir.resolve("part-00000.parquet");
            try (Connection c = DriverManager.getConnection("jdbc:duckdb:");
                 var st = c.createStatement()) {
                st.execute("CREATE TABLE cfp(trade_date DATE, code VARCHAR, score DOUBLE)");
                st.execute("INSERT INTO cfp VALUES (DATE '2024-01-02','600519',2.0)");
                st.execute("COPY cfp TO '" + part.toString().replace('\\', '/')
                    + "' (FORMAT PARQUET)");
            }
            var fp = customPanelFingerprint(data);
            writeDatasetManifest(root, "custom_factor_panel",
                "custom_factor_panel/panel_key=" + keyHash + "/year=2024/part-00000.parquet",
                Map.of("panel_key", keyHash, "year", 2024), fp, "2024-01-02");
            writeGlobalManifest(root, Map.of("custom_factor_panel", Map.of("watermark", "2024-01-02")));

            assertTrue(store.has(key, "2024-01-02"));
            assertEquals(2.0, store.read(key, "2024-01-02").get("600519"), 1e-9,
                "应优先读 custom_factor_panel Parquet");

            Path extra = panels.resolve(keyHash).resolve("2024-01-03.json");
            Files.writeString(extra, "{\"600519\":3.0}\n", StandardCharsets.UTF_8);
            assertEquals(1.0, store.read(key, "2024-01-02").get("600519"), 1e-9,
                "输出清单变化 stale 后应回退 JSON");
            Files.delete(extra);
            assertEquals(2.0, store.read(key, "2024-01-02").get("600519"), 1e-9);
        } finally {
            DuckDbAnalyticsReader.resetSharedCache();
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }
}
