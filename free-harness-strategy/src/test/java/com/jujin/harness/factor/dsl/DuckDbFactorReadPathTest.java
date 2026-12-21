package com.jujin.harness.factor.dsl;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 因子运行（MarketFactorDataProvider）在 DuckDB 分析层开关下读取 Parquet 的端到端回归。 */
class DuckDbFactorReadPathTest {

    @TempDir
    Path dir;

    @Test
    void factorDataProviderReadsParquetThroughDuckDb() throws Exception {
        String[] keys = {"harness.app.dir", "harness.data.dir", "harness.runtime.dir",
            "harness.config.dir", "harness.log.dir",
            DuckDbAnalyticsReader.ENABLED_PROP, DuckDbAnalyticsReader.DIR_PROP};
        var old = new LinkedHashMap<String, String>();
        for (String k : keys) old.put(k, System.getProperty(k));
        String oldPrefetchMin = System.getProperty("factor.run.prefetchMinCodes");
        try {
            Path app = dir.resolve("app");
            Path root = Files.createDirectories(app.resolve("analytics/v1"));
            Path kd = Files.createDirectories(root.resolve("kline_daily/year=2024"));
            Path fd = Files.createDirectories(root.resolve("factor_daily/year=2024"));
            Path findir = Files.createDirectories(root.resolve("fin_data_versions/year=2024"));
            try (Connection c = DriverManager.getConnection("jdbc:duckdb:");
                 var st = c.createStatement()) {
                st.execute("CREATE TABLE k(market VARCHAR, code VARCHAR, trade_date DATE,"
                    + " open DOUBLE, high DOUBLE, low DOUBLE, close DOUBLE, volume BIGINT, amount DOUBLE)");
                st.execute("INSERT INTO k VALUES"
                    + " ('CN','600519',DATE '2024-01-02',10,11,9,10,1000,10000),"
                    + " ('CN','600519',DATE '2024-01-03',11,12,10,12,2000,20000)");
                st.execute("COPY k TO '" + kd.resolve("part-00000.parquet").toString().replace('\\','/')
                    + "' (FORMAT PARQUET)");
                st.execute("CREATE TABLE f(market VARCHAR, code VARCHAR, trade_date DATE, factor DOUBLE)");
                st.execute("INSERT INTO f VALUES"
                    + " ('CN','600519',DATE '2024-01-02',0.8),"
                    + " ('CN','600519',DATE '2024-01-03',0.9)");
                st.execute("COPY f TO '" + fd.resolve("part-00000.parquet").toString().replace('\\','/')
                    + "' (FORMAT PARQUET)");
                st.execute("CREATE TABLE fin(code VARCHAR, report_date DATE, visible_date DATE,"
                    + " revision_id VARCHAR, observed_date DATE, publish_date DATE,"
                    + " revenue DOUBLE, net_profit DOUBLE, roe DOUBLE, eps DOUBLE, bps DOUBLE,"
                    + " gross_margin DOUBLE, net_margin DOUBLE, debt_ratio DOUBLE,"
                    + " current_ratio DOUBLE, revenue_yoy DOUBLE, profit_yoy DOUBLE,"
                    + " op_cf_ps DOUBLE, total_assets DOUBLE, total_equity DOUBLE)");
                st.execute("INSERT INTO fin VALUES ('600519',DATE '2023-12-31',DATE '2024-01-15',"
                    + " 'r1',DATE '2024-01-15',DATE '2024-01-15',100,10,15,1.5,20,30,20,50,1.5,10,8,2,500,300)");
                st.execute("COPY fin TO '" + findir.resolve("part-00000.parquet").toString().replace('\\','/')
                    + "' (FORMAT PARQUET)");
            }
            var specs = new LinkedHashMap<String, List<Part>>();
            specs.put("kline_daily", List.of(new Part("kline_daily/year=2024/part-00000.parquet", 2)));
            specs.put("factor_daily", List.of(new Part("factor_daily/year=2024/part-00000.parquet", 2)));
            specs.put("fin_data_versions", List.of(
                new Part("fin_data_versions/year=2024/part-00000.parquet", 1)));
            writeAnalyticsManifests(root, specs);
            System.setProperty("harness.app.dir", app.toString());
            System.setProperty("harness.data.dir", dir.resolve("data").toString());
            System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
            System.setProperty("harness.config.dir", dir.resolve("config").toString());
            System.setProperty("harness.log.dir", dir.resolve("logs").toString());
            System.setProperty(DuckDbAnalyticsReader.ENABLED_PROP, "true");
            System.setProperty(DuckDbAnalyticsReader.DIR_PROP, root.toString());

            var db = Database.create(PoolConfig.defaults(
                "jdbc:sqlite:" + dir.resolve("empty.db") + "?busy_timeout=10000", "sa", ""));
            try {
                var factors = new AdjustmentFactorStore(db);
                var kline = new KLineStore(db, factors);
                var fin = new FundamentalsStore(db);
                System.setProperty("factor.run.prefetchMinCodes", "1");
                var provider = new MarketFactorDataProvider(kline, fin, factors,
                    () -> List.of("600519"));
                provider.beginRange("2024-01-02", "2024-01-03");
                provider.prefetch(List.of("600519"));
                assertEquals(List.of("2024-01-02", "2024-01-03"),
                    provider.tradingDates("2024-01-02", "2024-01-03"));
                assertEquals(10.0, provider.value("600519", "2024-01-02", "close"), 1e-9);
                // PIT 复权：前收 raw(01-02)=10 在 asOf=01-03 锚下 = 10*0.8/0.9
                assertEquals(8.888888888, provider.value("600519", "2024-01-03", "pre_close"), 1e-6);
                assertEquals(0.35, provider.value("600519", "2024-01-03", "return_1d"), 1e-6);
                assertEquals(0.15, provider.value("600519", "2024-02-01", "roe"), 1e-9);
                assertTrue(provider.hasData("600519", "2024-01-02", "2024-01-03"));
            } finally {
                db.close();
            }
        } finally {
            for (var e : old.entrySet()) {
                if (e.getValue() == null) System.clearProperty(e.getKey());
                else System.setProperty(e.getKey(), e.getValue());
            }
            if (oldPrefetchMin == null) System.clearProperty("factor.run.prefetchMinCodes");
            else System.setProperty("factor.run.prefetchMinCodes", oldPrefetchMin);
        }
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
                .append(",\"partitionCount\":").append(e.getValue().size()).append("}");
        }
        String global = "{\"format\":\"free-harness-analytics\",\"layerVersion\":1,"
            + "\"generatorVersion\":\"test\",\"generatedAt\":\"2024-01-01T00:00:00Z\","
            + "\"source\":{},\"datasets\":{" + globalDatasets + "}}";
        Files.writeString(root.resolve("manifest.json"), global, StandardCharsets.UTF_8);
    }
}
