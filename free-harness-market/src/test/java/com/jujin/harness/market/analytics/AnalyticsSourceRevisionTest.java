package com.jujin.harness.market.analytics;

import com.jujin.freeway.db.Database;
import com.jujin.harness.testkit.TestDbs;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 源表 revision 触发器：聚合指纹看不出的 in-place UPDATE 也会让 revision 递增。 */
class AnalyticsSourceRevisionTest {

    @TempDir
    Path dir;

    @Test
    void insertUpdateDeleteAllBumpRevision() {
        var db = TestDbs.tempSqlite(dir);
        try {
            db.execute("CREATE TABLE universe_history(trade_date TEXT, code TEXT, name TEXT,"
                + " is_st INTEGER, PRIMARY KEY(trade_date, code))");
            AnalyticsSourceRevision.ensure(db);
            assertEquals("0", AnalyticsSourceRevision.revision(db, "universe_history"),
                "revision 表新建但该 dataset 尚无记录 → 视为 0");
            db.execute("INSERT INTO universe_history VALUES"
                + " ('2024-01-02','600519','贵州茅台',0)");
            assertEquals("1", AnalyticsSourceRevision.revision(db, "universe_history"));
            db.execute("UPDATE universe_history SET name='贵州茅台酒股份有限公司'"
                + " WHERE trade_date='2024-01-02' AND code='600519'");
            assertEquals("2", AnalyticsSourceRevision.revision(db, "universe_history"),
                "同名/同日期 UPDATE 必增 revision（旧聚合指纹 rows/watermark 看不出来）");
            db.execute("DELETE FROM universe_history WHERE code='600519'");
            assertEquals("3", AnalyticsSourceRevision.revision(db, "universe_history"));
        } finally {
            db.close();
        }
    }

    @Test
    void tradingCalendarReusesKlineDailyRevision() {
        var db = TestDbs.tempSqlite(dir);
        try {
            db.execute("CREATE TABLE kline_daily(market TEXT, code TEXT, trade_date TEXT)");
            AnalyticsSourceRevision.ensure(db);
            assertEquals("0", AnalyticsSourceRevision.revision(db, "trading_calendar"));
            db.execute("INSERT INTO kline_daily VALUES ('CN','600519','2024-01-02')");
            assertEquals("1", AnalyticsSourceRevision.revision(db, "trading_calendar"));
            assertEquals("1", AnalyticsSourceRevision.revision(db, "kline_daily"));
        } finally {
            db.close();
        }
    }

    @Test
    void appendToExtraMatchesPythonConvention() {
        assertEquals("abc|rev=2", AnalyticsSourceRevision.appendToExtra("abc", "2"));
        assertEquals("|rev=0", AnalyticsSourceRevision.appendToExtra(null, "0"));
        assertEquals("abc", AnalyticsSourceRevision.appendToExtra("abc", null),
            "旧库未安装 revision 表时保持旧指纹");
    }

    @Test
    @SuppressWarnings("unchecked")
    void sameDayInPlaceUpdateTurnsFreshReportStale() throws Exception {
        var props = new String[] {
            DuckDbAnalyticsReader.ENABLED_PROP, DuckDbAnalyticsReader.DIR_PROP
        };
        var old = new LinkedHashMap<String, String>();
        for (String p : props) old.put(p, System.getProperty(p));
        Database db = null;
        try {
            Path analytics = dir.resolve("analytics/v1");
            Files.createDirectories(analytics.resolve("_manifest"));
            db = TestDbs.tempSqlite(dir);
            db.execute("CREATE TABLE universe_history(trade_date TEXT, code TEXT, name TEXT,"
                + " is_st INTEGER, PRIMARY KEY(trade_date, code))");
            db.execute("INSERT INTO universe_history VALUES"
                + " ('2024-01-02','600519','贵州茅台',0)");
            AnalyticsSourceRevision.ensure(db);

            Files.writeString(analytics.resolve("manifest.json"), """
                {"format":"free-harness-analytics","layerVersion":1,
                 "datasets":{"universe_history":{"status":"complete",
                   "manifest":"_manifest/universe_history.json","rowCount":1,"partitionCount":0}}}
                """);
            Files.writeString(analytics.resolve("_manifest/universe_history.json"), """
                {"dataset":"universe_history","status":"complete","schemaVersion":1,
                 "format":"parquet","partitions":[],"partitionCount":0,"rowCount":1,
                 "sourceFingerprint":{"rows":"1","watermark":"2024-01-02","extra":"|rev=0"}}
                """);
            System.setProperty(DuckDbAnalyticsReader.ENABLED_PROP, "auto");
            System.setProperty(DuckDbAnalyticsReader.DIR_PROP, analytics.toString());
            DuckDbAnalyticsReader.shutdownAll();
            var reader = DuckDbAnalyticsReader.fromEnvironment(db);
            var fresh = (Map<String, Object>) reader.freshnessReport().get("universe_history");
            assertEquals("fresh", fresh.get("state"), String.valueOf(fresh));

            db.execute("UPDATE universe_history SET name='贵州茅台酒股份有限公司'"
                + " WHERE trade_date='2024-01-02' AND code='600519'");
            var stale = (Map<String, Object>) reader.freshnessReport().get("universe_history");
            assertEquals("stale", stale.get("state"),
                "同样 1 行、同样 MAX(trade_date)，UPDATE 之后也必须判 stale");
        } finally {
            DuckDbAnalyticsReader.shutdownAll();
            if (db != null) db.close();
            for (String p : props) {
                if (old.get(p) == null) System.clearProperty(p);
                else System.setProperty(p, old.get(p));
            }
        }
    }
}
