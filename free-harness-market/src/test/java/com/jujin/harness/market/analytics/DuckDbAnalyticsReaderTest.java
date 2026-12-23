package com.jujin.harness.market.analytics;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Java 读取层 DuckDB/Parquet 切换：空 SQLite + 有 Parquet 时必须返回 Parquet 数据；
 * 关闭开关时必须回退 SQLite（空）。
 */
class DuckDbAnalyticsReaderTest {

    @TempDir
    Path dir;

    private final String[] keys = {"harness.data.dir", "harness.home", "harness.runtime.dir",
        "harness.config.dir", "harness.log.dir",
        DuckDbAnalyticsReader.ENABLED_PROP, DuckDbAnalyticsReader.DIR_PROP};

    private Path writeParquetFixture() throws Exception {
        Path app = dir.resolve("app");
        Files.createDirectories(app.resolve("analytics/v1"));
        Path root = app.resolve("analytics/v1");
        Path klineDir = Files.createDirectories(root.resolve("kline_daily/year=2024"));
        Path weekDir = Files.createDirectories(root.resolve("kline_weekly/year=2024"));
        Path factorDir = Files.createDirectories(root.resolve("factor_daily/year=2024"));
        Path finDir = Files.createDirectories(root.resolve("fin_data_versions/year=2024"));
        Path indexDir = Files.createDirectories(root.resolve("kline_index/year=2024"));
        Path univDir = Files.createDirectories(root.resolve("universe_history/year=2024"));
        Path ceDir23 = Files.createDirectories(root.resolve("corporate_events/year=2023"));
        Path ceDir24 = Files.createDirectories(root.resolve("corporate_events/year=2024"));
        Path seDir = Files.createDirectories(root.resolve("stock_enrichment"));
        Path masterDir = Files.createDirectories(root.resolve("stock_master"));
        Path macroDir = Files.createDirectories(root.resolve("macro_series"));
        Path reportDir = Files.createDirectories(root.resolve("research_reports"));
        Path ihDir23 = Files.createDirectories(root.resolve("stock_industry_history/year=2023"));
        Path ihDir24 = Files.createDirectories(root.resolve("stock_industry_history/year=2024"));
        try (Connection c = DriverManager.getConnection("jdbc:duckdb:");
             var st = c.createStatement()) {
            st.execute("CREATE TABLE kline(market VARCHAR, code VARCHAR, trade_date DATE,"
                + " open DOUBLE, high DOUBLE, low DOUBLE, close DOUBLE, volume BIGINT, amount DOUBLE)");
            st.execute("INSERT INTO kline VALUES"
                + " ('CN','600519',DATE '2024-01-02',10,11,9,10,1000,10000),"
                + " ('CN','600519',DATE '2024-01-03',11,12,10,12,2000,20000)");
            st.execute("COPY kline TO '" + klineDir.resolve("part-00000.parquet").toString().replace("\\","/") + "' (FORMAT PARQUET)");
            st.execute("CREATE TABLE wk(market VARCHAR, code VARCHAR, trade_date DATE,"
                + " open DOUBLE, high DOUBLE, low DOUBLE, close DOUBLE, volume BIGINT, amount DOUBLE)");
            st.execute("INSERT INTO wk VALUES"
                + " ('CN','600519',DATE '2024-01-05',10,13,9,12,3000,30000)");
            st.execute("COPY wk TO '" + weekDir.resolve("part-00000.parquet").toString().replace("\\","/") + "' (FORMAT PARQUET)");
            st.execute("CREATE TABLE f(market VARCHAR, code VARCHAR, trade_date DATE, factor DOUBLE)");
            st.execute("INSERT INTO f VALUES"
                + " ('CN','600519',DATE '2024-01-02',0.8),"
                + " ('CN','600519',DATE '2024-01-03',0.9),"
                + " ('CN','600519',DATE '2024-01-04',1.0)");
            st.execute("COPY f TO '" + factorDir.resolve("part-00000.parquet").toString().replace("\\","/") + "' (FORMAT PARQUET)");
            st.execute("CREATE TABLE fin(code VARCHAR, report_date DATE, visible_date DATE,"
                + " revision_id VARCHAR, observed_date DATE, publish_date DATE,"
                + " revenue DOUBLE, net_profit DOUBLE, roe DOUBLE, eps DOUBLE, bps DOUBLE,"
                + " gross_margin DOUBLE, net_margin DOUBLE, debt_ratio DOUBLE,"
                + " current_ratio DOUBLE, revenue_yoy DOUBLE, profit_yoy DOUBLE,"
                + " op_cf_ps DOUBLE, total_assets DOUBLE, total_equity DOUBLE, fetched_at VARCHAR)");
            st.execute("INSERT INTO fin VALUES ('600519',DATE '2023-12-31',DATE '2024-01-15',"
                + " 'r1',DATE '2024-01-15',DATE '2024-01-15',100,10,15,1.5,20,30,20,50,1.5,10,8,2,500,300,"
                + " '2024-01-15T10:00:00Z')");
            // Superseded revision fetched later: must not make the current view look newer.
            st.execute("INSERT INTO fin VALUES ('600519',DATE '2023-12-31',DATE '2024-01-10',"
                + " 'r0',DATE '2024-01-10',DATE '2024-01-10',90,9,14,1.4,20,30,20,50,1.5,10,8,2,500,300,"
                + " '2024-12-31T10:00:00Z')");
            st.execute("COPY fin TO '" + finDir.resolve("part-00000.parquet").toString().replace("\\","/") + "' (FORMAT PARQUET)");
            st.execute("CREATE TABLE idx(code VARCHAR, trade_date DATE, open DOUBLE, high DOUBLE,"
                + " low DOUBLE, close DOUBLE, volume BIGINT)");
            st.execute("INSERT INTO idx VALUES ('SH000906', DATE '2024-01-02', 100, 101, 99, 100.5, 100000)");
            st.execute("COPY idx TO '" + indexDir.resolve("part-00000.parquet").toString().replace("\\","/") + "' (FORMAT PARQUET)");
            st.execute("CREATE TABLE univ(trade_date DATE, code VARCHAR, name VARCHAR, is_st BOOLEAN)");
            st.execute("INSERT INTO univ VALUES"
                + " (DATE '2024-01-02','600519','贵州茅台',false),"
                + " (DATE '2024-01-02','000001','*ST平安',true),"
                + " (DATE '2024-01-03','600519','贵州茅台',false)");
            st.execute("COPY univ TO '" + univDir.resolve("part-00000.parquet").toString().replace("\\","/") + "' (FORMAT PARQUET)");
            st.execute("CREATE TABLE ce(market VARCHAR, code VARCHAR, ex_date DATE,"
                + " dividend_per_share DOUBLE, per_share_bonus DOUBLE, allotment_ratio DOUBLE,"
                + " allotment_price DOUBLE, source VARCHAR, created_at VARCHAR)");
            st.execute("INSERT INTO ce VALUES"
                + " ('CN','600519',DATE '2023-06-20',0.5,0.0,0,0,'test','2023-06-01T00:00:00Z'),"
                + " ('CN','600519',DATE '2024-06-20',1.0,0.1,0,0,'test','2024-06-01T00:00:00Z')");
            st.execute("COPY (SELECT * FROM ce WHERE ex_date < DATE '2024-01-01') TO '"
                + ceDir23.resolve("part-00000.parquet").toString().replace("\\","/") + "' (FORMAT PARQUET)");
            st.execute("COPY (SELECT * FROM ce WHERE ex_date >= DATE '2024-01-01') TO '"
                + ceDir24.resolve("part-00000.parquet").toString().replace("\\","/") + "' (FORMAT PARQUET)");
            st.execute("CREATE TABLE se(market VARCHAR, code VARCHAR, industry VARCHAR,"
                + " concept_tags VARCHAR, enriched_at VARCHAR, updated_at VARCHAR)");
            st.execute("INSERT INTO se VALUES ('CN','600519','白酒','[\"白酒\",\"消费\"]',"
                + "'2024-01-01T00:00:00Z','2024-01-01T00:00:00Z')");
            st.execute("COPY se TO '" + seDir.resolve("part-00000.parquet").toString().replace("\\","/")
                + "' (FORMAT PARQUET)");
            st.execute("CREATE TABLE sm(market VARCHAR, code VARCHAR, name VARCHAR,"
                + " exchange VARCHAR, board VARCHAR, area VARCHAR, updated_at VARCHAR)");
            st.execute("INSERT INTO sm VALUES"
                + " ('CN','600519','贵州茅台','SSE','MAIN','贵州','2024-01-01T00:00:00Z'),"
                + " ('CN','000001','平安银行','SZSE','MAIN','深圳','2024-01-01T00:00:00Z')");
            st.execute("COPY sm TO '" + masterDir.resolve("part-00000.parquet").toString().replace("\\","/")
                + "' (FORMAT PARQUET)");
            st.execute("CREATE TABLE macro(series VARCHAR, period VARCHAR, value DOUBLE,"
                + " yoy DOUBLE, mom DOUBLE, unit VARCHAR, source VARCHAR, as_of VARCHAR)");
            st.execute("INSERT INTO macro VALUES"
                + " ('GDP','2024-Q2',5.2,4.8,0.5,'%','test','2024-07-15T00:00:00Z'),"
                + " ('GDP','2024-Q1',5.0,4.5,0.3,'%','test','2024-04-15T00:00:00Z')");
            st.execute("COPY macro TO '" + macroDir.resolve("part-00000.parquet").toString().replace("\\","/")
                + "' (FORMAT PARQUET)");
            st.execute("CREATE TABLE rr(info_code VARCHAR, code VARCHAR, title VARCHAR,"
                + " org VARCHAR, analysts VARCHAR, rating VARCHAR, rating_change VARCHAR,"
                + " publish_date DATE, industry VARCHAR, eps_this DOUBLE, pe_this DOUBLE,"
                + " eps_next DOUBLE, pe_next DOUBLE, pdf_url VARCHAR, source VARCHAR,"
                + " fetched_at VARCHAR)");
            st.execute("INSERT INTO rr VALUES"
                + " ('r1','600519','茅台深度','中信','张','买入','首次',DATE '2024-05-01',"
                + "'白酒',10.5,25.0,12.0,22.0,'http://pdf/1','eastmoney','2024-05-02T00:00:00Z'),"
                + " ('r2','600519','茅台跟踪','中金','李','增持','维持',DATE '2024-06-01',"
                + "'白酒',11.0,24.0,12.5,21.0,'http://pdf/2','eastmoney','2024-06-02T00:00:00Z')");
            st.execute("COPY rr TO '" + reportDir.resolve("part-00000.parquet").toString().replace("\\","/")
                + "' (FORMAT PARQUET)");
            st.execute("CREATE TABLE ih(market VARCHAR, code VARCHAR, industry VARCHAR,"
                + " concept_tags VARCHAR, effective_date DATE, source VARCHAR, created_at VARCHAR)");
            st.execute("INSERT INTO ih VALUES"
                + " ('CN','600519','旧行业','[\"旧概念\"]',DATE '2023-01-01','stock_info','2023-01-01T00:00:00Z'),"
                + " ('CN','600519','白酒','[\"白酒\",\"消费\"]',DATE '2024-01-01','stock_info','2024-01-01T00:00:00Z')");
            st.execute("COPY (SELECT * FROM ih WHERE effective_date < DATE '2024-01-01') TO '"
                + ihDir23.resolve("part-00000.parquet").toString().replace("\\","/") + "' (FORMAT PARQUET)");
            st.execute("COPY (SELECT * FROM ih WHERE effective_date >= DATE '2024-01-01') TO '"
                + ihDir24.resolve("part-00000.parquet").toString().replace("\\","/") + "' (FORMAT PARQUET)");
        }
        var specs = new LinkedHashMap<String, List<Part>>();
        specs.put("kline_daily", List.of(new Part("kline_daily/year=2024/part-00000.parquet", 2)));
        specs.put("kline_weekly", List.of(new Part("kline_weekly/year=2024/part-00000.parquet", 1)));
        specs.put("factor_daily", List.of(new Part("factor_daily/year=2024/part-00000.parquet", 3)));
        specs.put("fin_data_versions", List.of(new Part("fin_data_versions/year=2024/part-00000.parquet", 1)));
        specs.put("kline_index", List.of(new Part("kline_index/year=2024/part-00000.parquet", 1)));
        specs.put("universe_history", List.of(new Part("universe_history/year=2024/part-00000.parquet", 3)));
        specs.put("corporate_events", List.of(
            new Part("corporate_events/year=2023/part-00000.parquet", 1),
            new Part("corporate_events/year=2024/part-00000.parquet", 1)));
        specs.put("stock_enrichment", List.of(new Part("stock_enrichment/part-00000.parquet", 1)));
        specs.put("stock_master", List.of(new Part("stock_master/part-00000.parquet", 2)));
        specs.put("macro_series", List.of(new Part("macro_series/part-00000.parquet", 2)));
        specs.put("research_reports", List.of(new Part("research_reports/part-00000.parquet", 2)));
        specs.put("stock_industry_history", List.of(
            new Part("stock_industry_history/year=2023/part-00000.parquet", 1),
            new Part("stock_industry_history/year=2024/part-00000.parquet", 1)));
        writeAnalyticsManifests(root, specs);
        return app;
    }

    private record Part(String path, long rows) {}

    private static String sha256Hex(Path file) throws Exception {
        var md = MessageDigest.getInstance("SHA-256");
        try (var in = Files.newInputStream(file)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        var sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    /** 生成与 analytics_export.py 结构一致的全局/数据集 manifest（含 bytes/sha256）。 */
    private static void writeAnalyticsManifests(Path root, Map<String, List<Part>> specs)
            throws Exception {
        Path mdir = Files.createDirectories(root.resolve("_manifest"));
        var globalDatasets = new StringBuilder();
        for (var e : specs.entrySet()) {
            String ds = e.getKey();
            long rowCount = 0;
            long sizeBytes = 0;
            var partsJson = new StringBuilder();
            for (int i = 0; i < e.getValue().size(); i++) {
                Part p = e.getValue().get(i);
                Path fp = root.resolve(p.path());
                long bytes = Files.size(fp);
                rowCount += p.rows();
                sizeBytes += bytes;
                if (i > 0) partsJson.append(",");
                partsJson.append("{\"key\":{\"year\":2024},\"path\":\"").append(p.path())
                    .append("\",\"rows\":").append(p.rows())
                    .append(",\"bytes\":").append(bytes)
                    .append(",\"sha256\":\"").append(sha256Hex(fp)).append("\"}");
            }
            String dm = "{\"dataset\":\"" + ds + "\",\"schemaVersion\":1,"
                + "\"generatorVersion\":\"test\",\"generatedAt\":\"2024-01-01T00:00:00Z\","
                + "\"status\":\"complete\",\"format\":\"parquet\",\"compression\":\"ZSTD\","
                + "\"partitionBy\":[\"year\"],\"columns\":[],\"watermark\":null,"
                + "\"partitionCount\":" + e.getValue().size() + ",\"rowCount\":" + rowCount
                + ",\"sizeBytes\":" + sizeBytes + ",\"partitions\":[" + partsJson + "]}";
            Files.writeString(mdir.resolve(ds + ".json"), dm, StandardCharsets.UTF_8);
            if (globalDatasets.length() > 0) globalDatasets.append(",");
            globalDatasets.append("\"").append(ds).append("\":{")
                .append("\"status\":\"complete\",\"manifest\":\"_manifest/").append(ds)
                .append(".json\",\"rowCount\":").append(rowCount)
                .append(",\"partitionCount\":").append(e.getValue().size())
                .append(",\"watermark\":\"2024-01-03\"}");
        }
        String global = "{\"format\":\"free-harness-analytics\",\"layerVersion\":1,"
            + "\"generatorVersion\":\"test\",\"generatedAt\":\"2024-01-01T00:00:00Z\","
            + "\"source\":{},\"datasets\":{" + globalDatasets + "}}";
        Files.writeString(root.resolve("manifest.json"), global, StandardCharsets.UTF_8);
    }

    private Database emptyDb() {
        return Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("empty-" + System.nanoTime() + ".db")
                + "?busy_timeout=10000", "sa", ""));
    }

    private void applyProps(Path app, String enabled) {
        System.setProperty("harness.data.dir", app.toString());
        System.setProperty("harness.home", dir.resolve("data").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        System.setProperty(DuckDbAnalyticsReader.ENABLED_PROP, enabled);
        System.setProperty(DuckDbAnalyticsReader.DIR_PROP,
            app.resolve("analytics/v1").toString());
    }

    @Test
    void duckDbReadsKlineFactorsAndFundamentalsWhenEnabled() throws Exception {
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        try {
            Path app = writeParquetFixture();
            applyProps(app, "true");
            var reader = DuckDbAnalyticsReader.fromEnvironment();
            assertNotNull(reader, "reader 应按显式开关启用");
            assertTrue(reader.hasDataset("factor_daily"), "factor_daily parquet 应可见");
            assertEquals(3, reader.factors("600519", Market.CN).size(), "直连 reader 读因子");
            var db = emptyDb();
            try {
                var factors = new AdjustmentFactorStore(db);
                var kline = new KLineStore(db, factors);
                var fin = new FundamentalsStore(db);

                assertEquals(List.of(new BigDecimal("0.8"), new BigDecimal("0.9"),
                        new BigDecimal("1.0")),
                    factors.factors("600519", Market.CN).stream()
                        .map(AdjustmentFactorStore.Factor::factor).toList());

                var d2 = LocalDate.of(2024, 1, 2);
                var d3 = LocalDate.of(2024, 1, 3);
                // raw 读自 Parquet
                var raw = kline.query("600519", Market.CN, KLineStore.Period.DAILY,
                    d2, d3, KLineStore.ADJUST_NONE);
                assertEquals(2, raw.size());
                assertEquals(0, new BigDecimal("10").compareTo(raw.get(0).close()));
                // PIT QFQ：raw × f(t)/f(asOf)；asOf=01-03 时 01-02 应为 10×0.8/0.9
                var qfq = kline.query("600519", Market.CN, KLineStore.Period.DAILY,
                    d2, d3, KLineStore.ADJUST_QFQ, d3);
                assertEquals(2, qfq.size());
                assertEquals(0, new BigDecimal("8.8889").compareTo(qfq.get(0).close()));
                assertEquals(0, new BigDecimal("12.0000").compareTo(qfq.get(1).close()));
                // 批量 PIT QFQ 与逐股一致
                var batch = kline.batchQuery(Market.CN, KLineStore.Period.DAILY,
                    d2, d3, KLineStore.ADJUST_QFQ, d3);
                assertEquals(1, batch.stockCount());
                var bb = batch.forCode("600519");
                assertEquals(2, bb.size());
                assertEquals(0, new BigDecimal("8.8889").compareTo(bb.get(0).close()));
                assertEquals(0, new BigDecimal("0.9").compareTo(
                    kline.anchorFactors(Market.CN, d3).get("600519")));
                // 周线（物化数据集）
                var weekly = kline.query("600519", Market.CN, KLineStore.Period.WEEKLY,
                    LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 7), KLineStore.ADJUST_NONE);
                assertEquals(1, weekly.size());
                assertEquals(0, new BigDecimal("12").compareTo(weekly.get(0).close()));

                // 基本面：queryRows / queryHistory / query / loadAllRows
                var rows = fin.queryRows("600519");
                assertEquals(1, rows.size());
                assertEquals(0, new BigDecimal("1.5").compareTo(rows.get(0).eps()));
                assertEquals(LocalDate.of(2024, 1, 15), rows.get(0).visibleDate());
                assertTrue(fin.query("600519", LocalDate.of(2024, 2, 1)).contains("EPS:1.5"));
                // 基本面汇总/覆盖 API 读取
                var cov = fin.coverageRows();
                assertEquals(1, cov.size());
                assertEquals(1, cov.get(0).quarters());
                assertEquals(1, fin.quarterEnds("600519").size());
                assertEquals(LocalDate.of(2023, 12, 31), fin.earliestDate("600519").orElseThrow());
                assertEquals(LocalDate.of(2023, 12, 31), fin.latestReportDate("600519").orElseThrow());
                assertTrue(fin.latestHasPublishDate("600519"));
                assertEquals(0, fin.missingPublishDateCount("600519"));
                assertEquals(1, fin.count("600519"));
                assertTrue(fin.totalCount() >= 1);
                assertEquals(java.time.Instant.parse("2024-01-15T10:00:00Z"),
                    fin.latestFetchedAt("600519").orElseThrow(),
                    "latestFetchedAt must consider the latest revision, not superseded fetched_at");
                // K 线横截面/统计 API（/api/screen、/api/data/stats 等底层读取）
                var two = kline.latestTwoCloses(Market.CN, KLineStore.Period.DAILY);
                assertEquals(0, new BigDecimal("12").compareTo(two.get("600519")[0]));
                assertEquals(0, new BigDecimal("10").compareTo(two.get("600519")[1]));
                assertEquals(2, kline.recentDailyBars(Market.CN, KLineStore.Period.DAILY, 2).size());
                assertEquals(2, kline.recentDailyCloses(Market.CN, KLineStore.Period.DAILY, 2).size());
                assertEquals(LocalDate.of(2024, 1, 3),
                    kline.latestTradeDate(Market.CN, KLineStore.Period.DAILY).orElseThrow());
                assertEquals(1, kline.countDistinctCodes(Market.CN, KLineStore.Period.DAILY,
                    LocalDate.of(2024, 1, 1)));
                assertEquals(LocalDate.of(2024, 1, 3),
                    kline.latestDatesByCode(Market.CN, KLineStore.Period.DAILY,
                        LocalDate.of(2024, 1, 1)).get("600519"));
                assertEquals(2, kline.count("600519", Market.CN, KLineStore.Period.DAILY));
                // 因子覆盖校验 / 复权起点 / 覆盖边界 / 成交额映射
                assertEquals(LocalDate.of(2024, 1, 2),
                    kline.factorCoverageStart().orElseThrow());
                var bnds = kline.coverageBounds("600519", Market.CN, KLineStore.Period.DAILY);
                assertEquals(LocalDate.of(2024, 1, 2), bnds.earliest().orElseThrow());
                assertEquals(LocalDate.of(2024, 1, 3), bnds.latest().orElseThrow());
                var fc = kline.factorCoverage(LocalDate.of(2024, 1, 3), 1);
                assertEquals(1, fc.expected());
                assertEquals(1, fc.covered());
                assertEquals(2, kline.amountMap("600519", Market.CN, KLineStore.Period.DAILY).size());
                assertEquals(3, factors.count("600519", Market.CN));
                var idxStore = new com.jujin.harness.market.store.IndexKLineStore(db);
                assertEquals(1, idxStore.recordCount("SH000906"));
                var replay = fin.replayCoverage("600519");
                assertEquals(2, replay.versions(), "both revisions are retained for PIT replay");
                assertEquals(0, replay.legacyRevisions());
                // 宇宙历史快照读取（PIT）
                assertTrue(reader.universeLatestOnOrBefore(LocalDate.of(2024, 1, 2)).isPresent(),
                    "direct reader universe latest");
                var universe = new com.jujin.harness.market.store.UniverseHistoryStore(db);
                assertEquals(LocalDate.of(2024, 1, 2), universe.firstSnapshotDate().orElseThrow());
                assertEquals(LocalDate.of(2024, 1, 3), universe.lastSnapshotDate().orElseThrow());
                var snap = universe.latestOnOrBefore(LocalDate.of(2024, 1, 2)).orElseThrow();
                assertEquals("贵州茅台", snap.nameByCode().get("600519"));
                assertTrue(snap.isSt("000001"));
                assertEquals(com.jujin.harness.market.service.UniverseCoverage.Status.COVERED,
                    universe.coverage(LocalDate.of(2024, 1, 2), LocalDate.of(2024, 1, 3)).status());
                assertTrue(fin.queryHistory("600519", LocalDate.of(2024, 2, 1), 0, 5)
                    .get(0).contains("\"eps\":1.5"));
                assertEquals(2, fin.loadAllRows().get("600519").size(), "both raw revisions are exported");
            } finally {
                db.close();
            }
        } finally {
            DuckDbAnalyticsReader.shutdownAll();
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }

    @Test
    void corruptManifestOrPartitionFallsBackToSqlite() throws Exception {
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        try {
            Path app = writeParquetFixture();
            applyProps(app, "true");
            var db = emptyDb();
            try {
                var d2 = LocalDate.of(2024, 1, 2);
                var d3 = LocalDate.of(2024, 1, 3);
                var okKline = new KLineStore(db, new AdjustmentFactorStore(db));
                assertEquals(2, okKline.query("600519", Market.CN, KLineStore.Period.DAILY,
                    d2, d3, KLineStore.ADJUST_NONE).size(), "合法 manifest 应读 Parquet");

                // 1) dataset status != complete → 回退 SQLite（空库）
                Path dm = app.resolve("analytics/v1/_manifest/kline_daily.json");
                String original = Files.readString(dm, StandardCharsets.UTF_8);
                Files.writeString(dm, original.replace("\"status\":\"complete\"",
                    "\"status\":\"partial\""), StandardCharsets.UTF_8);
                var badStatus = new KLineStore(db, new AdjustmentFactorStore(db));
                assertTrue(badStatus.query("600519", Market.CN, KLineStore.Period.DAILY,
                    d2, d3, KLineStore.ADJUST_NONE).isEmpty(),
                    "status!=complete 应视为数据集不可用并回退 SQLite");
                // 因子数据集仍合法，不应被 kline_daily 的问题拖累
                assertEquals(3, new AdjustmentFactorStore(db)
                    .factors("600519", Market.CN).size());

                // 2) 恢复 manifest，但翻转 Parquet 字节（size 不变）→ sha256 不匹配回退
                Files.writeString(dm, original, StandardCharsets.UTF_8);
                Path parquet = app.resolve(
                    "analytics/v1/kline_daily/year=2024/part-00000.parquet");
                byte[] bytes = Files.readAllBytes(parquet);
                bytes[0] ^= 0x55;
                Thread.sleep(20);
                Files.write(parquet, bytes);
                DuckDbAnalyticsReader.resetSharedCache();
                var badHash = new KLineStore(db, new AdjustmentFactorStore(db));
                assertTrue(badHash.query("600519", Market.CN, KLineStore.Period.DAILY,
                    d2, d3, KLineStore.ADJUST_NONE).isEmpty(),
                    "sha256 不匹配应视为数据集不可用并回退 SQLite");
            } finally {
                db.close();
            }
        } finally {
            DuckDbAnalyticsReader.shutdownAll();
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }

    @Test
    void staleSourceFingerprintFallsBackInAutoModeAndForcedOverrideWorks() throws Exception {
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        try {
            Path app = writeParquetFixture();
            Path dm = app.resolve("analytics/v1/_manifest/kline_daily.json");
            String text = Files.readString(dm, StandardCharsets.UTF_8);
            String fp = "\"sourceFingerprint\":{\"rows\":\"2\",\"watermark\":\"2024-01-03\",\"extra\":null},";
            Files.writeString(dm, text.replace("\"schemaVersion\":1,", "\"schemaVersion\":1," + fp),
                StandardCharsets.UTF_8);
            applyProps(app, "auto");
            var db = emptyDb();
            try {
                var d2 = LocalDate.of(2024, 1, 2);
                var d3 = LocalDate.of(2024, 1, 3);
                // 空 SQLite 当前指纹(0/null) != manifest(2/2024-01-03) → auto stale 回退 SQLite（空）
                var autoStore = new KLineStore(db, new AdjustmentFactorStore(db));
                assertTrue(autoStore.query("600519", Market.CN, KLineStore.Period.DAILY,
                    d2, d3, KLineStore.ADJUST_NONE).isEmpty(),
                    "auto 模式下源数据指纹不一致应判定 stale 并回退 SQLite");

                // 显式 enabled=true：仍可用（WARN 强制使用 Parquet）
                System.setProperty(DuckDbAnalyticsReader.ENABLED_PROP, "true");
                var forced = new KLineStore(db, new AdjustmentFactorStore(db));
                assertEquals(2, forced.query("600519", Market.CN, KLineStore.Period.DAILY,
                    d2, d3, KLineStore.ADJUST_NONE).size(),
                    "显式强制开启时应跳过 stale 回退读取 Parquet");

                // 源库补齐同指纹（2 行/max=2024-01-03）后 auto 重新认为新鲜；读到的仍是 Parquet 值
                db.execute("INSERT INTO kline_daily(market, code, trade_date, open, high, low,"
                    + " close, volume, amount, adjust) VALUES"
                    + " ('CN','600519','2024-01-02',99,99,99,99,1,1,'NONE'),"
                    + " ('CN','600519','2024-01-03',99,99,99,99,1,1,'NONE')");
                System.setProperty(DuckDbAnalyticsReader.ENABLED_PROP, "auto");
                DuckDbAnalyticsReader.resetSharedCache();
                var fresh = new KLineStore(db, new AdjustmentFactorStore(db));
                var bars = fresh.query("600519", Market.CN, KLineStore.Period.DAILY,
                    d2, d3, KLineStore.ADJUST_NONE);
                assertEquals(2, bars.size());
                assertEquals(0, new BigDecimal("10").compareTo(bars.get(0).close()),
                    "指纹匹配后应读 Parquet（close=10）而非 SQLite 写入的 99");
            } finally {
                db.close();
            }
        } finally {
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }

    @Test
    void sharedReaderLifecycleDynamicManifestAndConfig() throws Exception {
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        String oldTtl = System.getProperty("analytics.duckdb.freshnessTtlSeconds");
        String oldTemp = System.getProperty("analytics.duckdb.tempDir");
        try {
            Path app = dir.resolve("app");
            Path root = Files.createDirectories(app.resolve("analytics/v1"));
            applyProps(app, "auto");
            Path temp = dir.resolve("duck-tmp");
            System.setProperty("analytics.duckdb.tempDir", temp.toString());
            var db = emptyDb();
            try {
                // auto 模式启动时 manifest 尚未生成：reader 仍共享创建，hasDataset=false 回退 SQLite
                var r1 = DuckDbAnalyticsReader.fromEnvironment(db);
                assertNotNull(r1);
                var r2 = DuckDbAnalyticsReader.fromEnvironment(db);
                assertSame(r1, r2, "同一 root/db/mode 应复用共享 reader 实例");
                assertFalse(r1.hasDataset("kline_daily"), "无 manifest 时数据集不可用");

                // 动态写入 manifest/Parquet 后，同一共享 reader 自动 reload 并使用分析层
                Path fixtureApp = writeParquetFixture();
                assertEquals(app, fixtureApp);
                assertTrue(r1.hasDataset("kline_daily"), "manifest 出现后应自动重新校验通过");
                var bars = r1.queryRaw("600519", Market.CN, KLineStore.Period.DAILY,
                    LocalDate.of(2024, 1, 2), LocalDate.of(2024, 1, 3));
                assertEquals(2, bars.size(), "共享 reader 应从 Parquet 读到数据");
                assertTrue(Files.isDirectory(temp), "应创建并配置 DuckDB temp_directory");

                // 生命周期：shutdownAll 关闭连接并清空共享缓存；下次取到新实例
                DuckDbAnalyticsReader.shutdownAll();
                var r3 = DuckDbAnalyticsReader.fromEnvironment(db);
                assertNotSame(r1, r3, "shutdownAll 后应创建新 reader");
                r3.close(); // close 幂等
                r3.close();
            } finally {
                DuckDbAnalyticsReader.shutdownAll();
                db.close();
            }
        } finally {
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
            if (oldTtl == null) System.clearProperty("analytics.duckdb.freshnessTtlSeconds");
            else System.setProperty("analytics.duckdb.freshnessTtlSeconds", oldTtl);
            if (oldTemp == null) System.clearProperty("analytics.duckdb.tempDir");
            else System.setProperty("analytics.duckdb.tempDir", oldTemp);
        }
    }

    @Test
    void disabledFallsBackToEmptySqlite() throws Exception {
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        try {
            Path app = writeParquetFixture();
            applyProps(app, "false");
            var db = emptyDb();
            try {
                var factors = new AdjustmentFactorStore(db);
                var kline = new KLineStore(db, factors);
                var fin = new FundamentalsStore(db);
                assertTrue(factors.factors("600519", Market.CN).isEmpty());
                assertTrue(kline.query("600519", Market.CN, KLineStore.Period.DAILY,
                    LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 5),
                    KLineStore.ADJUST_NONE).isEmpty());
                assertTrue(fin.queryRows("600519").isEmpty());
                assertTrue(fin.query("600519", LocalDate.of(2024, 2, 1)).isBlank());
            } finally {
                db.close();
            }
        } finally {
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }

    @Test
    void factorRangeConcurrentPoolAndSqliteRangeFallback() throws Exception {
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        String oldConn = System.getProperty("analytics.duckdb.connections");
        try {
            Path app = writeParquetFixture();
            applyProps(app, "true");
            System.setProperty("analytics.duckdb.connections", "2");
            DuckDbAnalyticsReader.resetSharedCache();
            var reader = DuckDbAnalyticsReader.fromEnvironment();
            assertNotNull(reader);
            var d2 = LocalDate.of(2024, 1, 2);
            var d3 = LocalDate.of(2024, 1, 3);
            var d4 = LocalDate.of(2024, 1, 4);
            var ranged = reader.factors("600519", Market.CN, d2, d3);
            assertEquals(2, ranged.size(), "factor range 应只返回 [from,to]");
            assertEquals(0, new BigDecimal("0.8").compareTo(ranged.get(0).factor()));
            assertEquals(0, new BigDecimal("0.9").compareTo(ranged.get(1).factor()));
            var byRange = reader.factorsByRange(Market.CN, d2, d3);
            assertEquals(2, byRange.get("600519").size(), "factorsByRange 一次返回区间因子");
            var allFin = reader.queryRowsByCode();
            assertEquals(1, allFin.get("600519").size(), "queryRowsByCode 去重返回最新修订");

            var pool = Executors.newFixedThreadPool(4);
            try {
                var futures = new ArrayList<Future<Integer>>();
                for (int i = 0; i < 8; i++) {
                    futures.add(pool.submit(() -> {
                        int n = 0;
                        for (int j = 0; j < 20; j++) {
                            n += reader.queryRaw("600519", Market.CN, KLineStore.Period.DAILY,
                                d2, d3).size();
                            n += reader.factors("600519", Market.CN, d2, d3).size();
                        }
                        return n;
                    }));
                }
                for (var f : futures) {
                    assertEquals(80, f.get(30, TimeUnit.SECONDS), "连接池并发读结果应完整");
                }
            } finally {
                pool.shutdownNow();
            }

            // SQLite 回退路径的 range 因子接口
            System.setProperty(DuckDbAnalyticsReader.ENABLED_PROP, "false");
            DuckDbAnalyticsReader.shutdownAll();
            var db = emptyDb();
            try {
                var fs = new AdjustmentFactorStore(db);
                fs.upsertFactors("600519", Market.CN, List.of(
                    new AdjustmentFactorStore.Factor(d2, new BigDecimal("0.8")),
                    new AdjustmentFactorStore.Factor(d3, new BigDecimal("0.9")),
                    new AdjustmentFactorStore.Factor(d4, new BigDecimal("1.0"))));
                assertEquals(2, fs.factors("600519", Market.CN, d2, d3).size());
                assertEquals(1, fs.factors("600519", Market.CN, d4, null).size());
                assertEquals(3, fs.factors("600519", Market.CN).size());
                assertEquals(2, fs.factorsByRange(Market.CN, d2, d3).get("600519").size(),
                    "SQLite 回退路径 factorsByRange 应返回区间因子");
            } finally {
                db.close();
            }
        } finally {
            DuckDbAnalyticsReader.shutdownAll();
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
            if (oldConn == null) System.clearProperty("analytics.duckdb.connections");
            else System.setProperty("analytics.duckdb.connections", oldConn);
        }
    }

    @Test
    void metricsSnapshotTracksReadsFallbacksManifestAndPool() throws Exception {
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        try {
            Path app = writeParquetFixture();
            applyProps(app, "true");
            DuckDbAnalyticsReader.resetSharedCache();
            var reader = DuckDbAnalyticsReader.fromEnvironment();
            assertNotNull(reader);
            var d2 = LocalDate.of(2024, 1, 2);
            var d3 = LocalDate.of(2024, 1, 3);
            assertEquals(2, reader.queryRaw("600519", Market.CN, KLineStore.Period.DAILY,
                d2, d3).size());
            assertEquals(3, reader.factors("600519", Market.CN).size());
            assertFalse(reader.hasDataset("missing_dataset"), "缺失数据集应触发回退计数");

            @SuppressWarnings("unchecked")
            var snap = DuckDbAnalyticsReader.metricsSnapshot();
            var reads = (Map<String, Object>) snap.get("reads");
            assertTrue(((Number) reads.get("ok")).longValue() >= 2, "应记录成功查询数");
            var byDs = (Map<String, Object>) reads.get("byDataset");
            assertNotNull(byDs.get("kline_daily"), "按数据集统计: " + byDs);
            assertNotNull(byDs.get("factor_daily"));
            var klineReads = (Map<String, Object>) byDs.get("kline_daily");
            assertTrue(((Number) klineReads.get("totalMs")).doubleValue() >= 0.0);
            assertTrue(klineReads.containsKey("avgMs"));
            assertTrue(klineReads.containsKey("maxMs"));

            var fallbacks = (Map<String, Object>) snap.get("fallbacks");
            assertTrue(((Number) fallbacks.get("total")).longValue() >= 1);
            var byReason = (Map<String, Object>) fallbacks.get("byReason");
            assertNotNull(byReason.get("datasetInvalid"), "回退原因应可见: " + byReason);
            var pool = (Map<String, Object>) snap.get("pool");
            assertEquals(1L, ((Number) pool.get("readers")).longValue());
            assertTrue(((Number) pool.get("maxConnections")).intValue() >= 1);
            assertTrue(pool.containsKey("active"));
            assertTrue(pool.containsKey("idle"));

            var manifest = DuckDbAnalyticsReader.manifestSummary();
            assertTrue((Boolean) manifest.get("exists"));
            assertTrue((Boolean) manifest.get("valid"));
            assertNotNull(manifest.get("datasets"));
            var status = DuckDbAnalyticsReader.statusSnapshot();
            assertTrue(status.containsKey("manifest"));
            assertTrue(status.containsKey("reads"));
            assertTrue(status.containsKey("fallbacks"));
            assertTrue(status.containsKey("pool"));
        } finally {
            DuckDbAnalyticsReader.resetSharedCache();
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }

    @Test
    void corporateEventsEnrichmentAndIndustryHistoryReadFromParquetStores() throws Exception {
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        try {
            Path app = writeParquetFixture();
            applyProps(app, "true");
            DuckDbAnalyticsReader.resetSharedCache();
            var db = emptyDb();
            try {
                var events = new com.jujin.harness.market.store.CorporateEventStore(db);
                var evs = events.events("600519", Market.CN);
                assertEquals(2, evs.size());
                assertEquals(LocalDate.of(2023, 6, 20), evs.get(0).exDate());
                assertEquals(0, new BigDecimal("0.5").compareTo(evs.get(0).dividendPerShare()));
                assertEquals(LocalDate.of(2024, 6, 20), evs.get(1).exDate());
                assertEquals(2, events.count("600519", Market.CN));

                var enrichment = new com.jujin.harness.market.store.StockEnrichmentStore(db);
                var entry = enrichment.get("600519", Market.CN).orElseThrow();
                assertEquals("白酒", entry.industry());
                assertEquals(List.of("白酒", "消费"), entry.conceptTags());
                assertEquals(java.time.Instant.parse("2024-01-01T00:00:00Z"), entry.enrichedAt());
                assertEquals(1, enrichment.count(Market.CN));
                assertEquals(1, enrichment.loadAll(Market.CN).size());
                assertTrue(enrichment.fingerprintMaterial(Market.CN).contains("600519|白酒"));

                var history = new com.jujin.harness.market.store.IndustryHistoryStore(db);
                assertEquals("旧行业", history.industryAt("600519", LocalDate.of(2023, 6, 1)));
                assertEquals("白酒", history.industryAt("600519", LocalDate.of(2024, 6, 1)));
                assertEquals("旧行业", history.snapshotAt(LocalDate.of(2023, 6, 1)).get("600519"));
                assertEquals("白酒", history.snapshotAt(LocalDate.of(2024, 6, 1)).get("600519"));
                var concepts = history.conceptHistory(Market.CN).get("600519");
                assertEquals(2, concepts.size());
                assertEquals(List.of("白酒", "消费"), concepts.get(1).conceptTags());
                assertEquals(2L, ((Number) history.coverage().get("records")).longValue());
                assertEquals("2023-01-01", history.coverage().get("replayFrom"));
                assertEquals("2024-01-01", history.coverage().get("replayTo"));
                assertTrue(history.fingerprintMaterial(Market.CN).contains("600519|2024-01-01|白酒|"));
            } finally {
                db.close();
            }
        } finally {
            DuckDbAnalyticsReader.resetSharedCache();
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }

    @Test
    void stockMasterLoadsFromParquetThroughStockInfoIndex() throws Exception {
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        try {
            Path app = writeParquetFixture();
            applyProps(app, "true");
            DuckDbAnalyticsReader.resetSharedCache();
            var db = emptyDb();
            try {
                var history = new com.jujin.harness.market.store.UniverseHistoryStore(db);
                var index = new com.jujin.harness.market.service.StockInfoIndex(null, history, db);
                index.ensureLoaded();
                assertEquals(2, index.size(), "空 SQLite 下应从 stock_master Parquet 装载");
                var id = index.getIdentity("600519");
                assertNotNull(id);
                assertEquals("贵州茅台", id.name());
                var core = index.getCore(id);
                assertNotNull(core);
                assertEquals(com.jujin.harness.market.Exchange.SSE, core.exchange());
                assertEquals(com.jujin.harness.market.Board.MAIN, core.board());
                assertEquals("贵州", core.area());
                assertTrue(index.allCnCodes().contains("600519"));
                assertTrue(index.allCnCodes().contains("000001"));
            } finally {
                db.close();
            }
        } finally {
            DuckDbAnalyticsReader.resetSharedCache();
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }

    @Test
    void macroAndResearchReportStoresReadFromParquet() throws Exception {
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        try {
            Path app = writeParquetFixture();
            applyProps(app, "true");
            DuckDbAnalyticsReader.resetSharedCache();
            var db = emptyDb();
            try {
                var macro = new com.jujin.harness.market.store.MacroStore(db);
                var series = macro.query("GDP", 10);
                assertEquals(2, series.size());
                assertEquals("2024-Q2", series.get(0).period(), "应按 period 新→旧");
                assertEquals(5.2, series.get(0).value(), 1e-9);
                assertEquals(1, macro.query("GDP", 1).size());

                var reports = new com.jujin.harness.market.store.ResearchReportStore(db);
                var all = reports.query("600519", LocalDate.of(2024, 1, 1), null, 10);
                assertEquals(2, all.size());
                assertEquals("r2", all.get(0).infoCode(), "应按 publish_date 倒序");
                assertEquals(LocalDate.of(2024, 6, 1), all.get(0).publishDate());
                var filtered = reports.query("600519", LocalDate.of(2024, 1, 1), "中信", 10);
                assertEquals(1, filtered.size());
                assertEquals("r1", filtered.get(0).infoCode());
                assertEquals(0, reports.query("600519", LocalDate.of(2025, 1, 1), null, 10).size());
            } finally {
                db.close();
            }
        } finally {
            DuckDbAnalyticsReader.resetSharedCache();
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }

    @Test
    void queryRawFiltersInvalidParquetBarsLikeSqlite() throws Exception {
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        try {
            Path app = dir.resolve("badbar-app");
            Path root = Files.createDirectories(app.resolve("analytics/v1"));
            Path kd = Files.createDirectories(root.resolve("kline_daily/year=2024"));
            try (Connection c = DriverManager.getConnection("jdbc:duckdb:");
                 var st = c.createStatement()) {
                st.execute("CREATE TABLE k(market VARCHAR, code VARCHAR, trade_date DATE,"
                    + " open DOUBLE, high DOUBLE, low DOUBLE, close DOUBLE, volume BIGINT, amount DOUBLE)");
                st.execute("INSERT INTO k VALUES"
                    + " ('CN','600519',DATE '2024-01-02',10,11,9,10,1000,10000),"
                    + " ('CN','600519',DATE '2024-01-03',10,9,11,10,1000,10000)");
                st.execute("COPY k TO '" + kd.resolve("part-00000.parquet").toString()
                    .replace("\\", "/") + "' (FORMAT PARQUET)");
            }
            writeAnalyticsManifests(root, Map.of("kline_daily",
                List.of(new Part("kline_daily/year=2024/part-00000.parquet", 2))));
            applyProps(app, "true");
            DuckDbAnalyticsReader.resetSharedCache();
            var reader = DuckDbAnalyticsReader.fromEnvironment();
            assertNotNull(reader);
            var rows = reader.queryRaw("600519", Market.CN, KLineStore.Period.DAILY,
                LocalDate.of(2024, 1, 1), LocalDate.of(2024, 1, 5));
            assertEquals(1, rows.size(), "high<low invalid bar must be filtered in Parquet path");
            assertEquals(LocalDate.of(2024, 1, 2), rows.get(0).date());
        } finally {
            DuckDbAnalyticsReader.resetSharedCache();
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
        }
    }
}
