package com.jujin.harness.market.store;
import com.jujin.harness.market.store.FundamentalsStore;

import com.jujin.harness.market.client.FundamentalsClient;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * FundamentalsStore 真实 H2 集成测试 — upsert、as-of 查询、抓取时戳。
 */
class FundamentalsStoreTest {

    private static Database db;
    private static FundamentalsStore store;

    private static FundamentalsClient.FinIndicator ind(String reportDate, double roe) {
        return new FundamentalsClient.FinIndicator(reportDate, null, "年报",
            100.0, 10.0, 10.0, 12.0, 30.0, 15.0, roe, 3.0,
            1.0, 6.0, 40.0, 1.5, 2.0, 500.0, 300.0);
    }

    private static FundamentalsClient.FinIndicator indPublished(String reportDate, String publishDate) {
        return new FundamentalsClient.FinIndicator(reportDate, publishDate, "季报",
            100.0, 10.0, 10.0, 12.0, 30.0, 15.0, 10.0, 3.0,
            1.0, 6.0, 40.0, 1.5, 2.0, 500.0, 300.0);
    }

    private static FundamentalsClient.FinIndicator indPublishedEps(
            String reportDate, String publishDate, double eps) {
        return new FundamentalsClient.FinIndicator(reportDate, publishDate, "季报",
            100.0, 10.0, 10.0, 12.0, 30.0, 15.0, 10.0, 3.0,
            eps, 6.0, 40.0, 1.5, 2.0, 500.0, 300.0);
    }

    @BeforeAll
    static void setUp() {
        String url = "jdbc:sqlite:" + java.nio.file.Path.of(
            System.getProperty("java.io.tmpdir"), "fin-" + System.nanoTime() + ".db")
            + "?busy_timeout=10000";
        db = Database.create(PoolConfig.defaults(url, "sa", ""));
        store = new FundamentalsStore(db);
    }

    @AfterAll
    static void tearDown() {
        db.close();
    }

    @Test
    void upsertAndQueryRespectPublishLag() {
        store.upsert("600519", List.of(
            ind("2024-06-30", 12.0), ind("2024-09-30", 13.0)));

        // as-of = 报表日 + 90 天出版滞后
        String latest = store.query("600519", LocalDate.of(2024, 12, 30));
        assertTrue(latest.contains("ROE:13"), "应返回最新一期 ROE=13: " + latest);

        // as-of 早于出版滞后 → 该期不可见
        String early = store.query("600519", LocalDate.of(2024, 10, 1));
        assertFalse(early.contains("ROE:13"), "出版滞后期内不应看到 09-30 报表");
        assertTrue(early.contains("ROE:12"));
    }

    @Test
    void restatementKeepsHistoricalDisclosure() {
        store.upsert("600003", List.of(indPublishedEps("2024-09-30", "2024-10-15", 1.0)));
        store.upsert("600003", List.of(indPublishedEps("2024-09-30", "2024-11-20", 2.0)));

        assertTrue(store.query("600003", LocalDate.of(2024, 10, 20)).contains("EPS:1"),
            "更正公告前应看到原披露值");
        assertTrue(store.query("600003", LocalDate.of(2024, 11, 25)).contains("EPS:2"),
            "更正公告后应看到新值");
    }

    @Test
    void sameVisibleDateCorrectionKeepsRevision() {
        store.upsert("600007", List.of(indPublishedEps("2024-09-30", "2024-10-15", 1.0)));
        store.upsert("600007", List.of(indPublishedEps("2024-09-30", "2024-10-15", 2.0)));

        // 同一公告日的更正保留旧修订；历史 as-of 仍看到原披露值
        assertTrue(store.query("600007", LocalDate.of(2024, 10, 20)).contains("EPS:1"),
            "同一公告日更正不能覆盖历史可见值");
        assertTrue(store.query("600007", com.jujin.harness.market.TimeUtils.nowCn().plusDays(1))
            .contains("EPS:2"), "更正应在实际首次观测后可见");
        assertEquals(2, store.loadAllRows().get("600007").size(),
            "同一公告日的两个修订都应保留");
    }

    @Test
    void reopeningStoreDoesNotBackdateLatestSnapshot() {
        var code = "600010";
        store.upsert(code, List.of(indPublishedEps("2024-09-30", "2024-10-15", 1.0)));
        store.upsert(code, List.of(indPublishedEps("2024-09-30", "2024-10-15", 2.0)));
        var reopened = new FundamentalsStore(db);
        assertEquals(2, reopened.loadAllRows().get(code).size());
        assertEquals(0L, reopened.replayCoverage(code).legacyRevisions());
        assertTrue(reopened.query(code, LocalDate.of(2024, 10, 20)).contains("EPS:1"));
        assertTrue(reopened.query(code, com.jujin.harness.market.TimeUtils.nowCn()).contains("EPS:2"));
    }

    @Test
    void previouslyBackdatedLegacyRowLosesOnlyExactTies() {
        var code = "600011";
        store.upsert(code, List.of(indPublishedEps("2024-09-30", "2024-10-15", 1.0)));
        store.upsert(code, List.of(indPublishedEps("2024-09-30", "2024-10-15", 2.0)));
        db.execute("""
            INSERT INTO fin_data_versions(code, report_date, visible_date, revision_id,
                                          observed_date, publish_date, eps)
            VALUES ('600011', '2024-09-30', '2024-10-15', 'legacy',
                    '2024-10-15', '2024-10-15', 2)""");
        var reopened = new FundamentalsStore(db);
        var early = LocalDate.of(2024, 10, 20);
        assertEquals(1L, reopened.replayCoverage(code).legacyRevisions());
        assertTrue(reopened.query(code, early).contains("EPS:1"));
        assertTrue(reopened.queryHistoryStrict(code, early, 90, 1).get(0).contains("\"eps\":1"));
        var rows = reopened.loadAllRows().get(code);
        assertEquals(3, rows.size());
        // 批量面板按返回顺序取每个报告期第一条已可见的修订。
        var firstVisible = rows.stream().filter(r -> !r.observedDate().isAfter(early))
            .findFirst().orElseThrow();
        assertEquals(1, firstVisible.eps().intValueExact());
        assertEquals(2, rows.get(0).eps().intValueExact());
        assertTrue(reopened.query(code, com.jujin.harness.market.TimeUtils.nowCn()).contains("EPS:2"));
    }

    @Test
    void snapshotTableIsLatestViewOfVersionsAndNoDoubleWrite() {
        store.upsert("600009", List.of(indPublishedEps("2024-09-30", "2024-10-15", 1.0)));
        store.upsert("600009", List.of(indPublishedEps("2024-09-30", "2024-11-20", 2.0)));
        assertEquals("view",
            db.query("SELECT type FROM sqlite_master WHERE name = 'fin_data'")
                .one(com.jujin.freeway.db.Row.class).get().asString("type"));
        assertEquals(1, store.count("600009"), "视图按报告期去重，不随修订膨胀");
        assertEquals(2, store.loadAllRows().get("600009").size(), "版本表保留两个修订");
        var snap = db.query("SELECT eps FROM fin_data WHERE code = '600009'")
            .list(com.jujin.freeway.db.Row.class);
        assertEquals(1, snap.size());
        assertEquals(2, snap.get(0).asBigDecimal("eps").intValueExact(),
            "兼容视图应返回最新可见修订");
    }

    @Test
    void loadAllRowsIncludesAllVisibleVersions() {
        store.upsert("600004", List.of(indPublishedEps("2024-09-30", "2024-10-15", 1.0)));
        store.upsert("600004", List.of(indPublishedEps("2024-09-30", "2024-11-20", 2.0)));
        var rows = store.loadAllRows().get("600004");
        assertNotNull(rows);
        assertEquals(2, rows.size(), "批量预装必须同时包含旧版和更正版: " + rows);
    }

    @Test
    void patchPublishDatesUpdatesVersionVisibility() {
        store.upsert("600006", List.of(ind("2024-09-30", 9.0)));
        assertEquals(1, store.patchPublishDates("600006",
            java.util.Map.of(LocalDate.of(2024, 9, 30), LocalDate.of(2024, 10, 20))));

        // 版本查询必须立即看到补写后的公告日，不能等进程重启
        assertTrue(store.query("600006", LocalDate.of(2024, 10, 21)).contains("ROE:9"),
            "版本表 visible_date/publish_date 应同事务更新");
        var rows = store.loadAllRows().get("600006");
        assertNotNull(rows);
        assertEquals(LocalDate.of(2024, 10, 20), rows.get(0).visibleDate());
        assertEquals(LocalDate.of(2024, 10, 20), rows.get(0).publishDate());
    }

    @Test
    void replayCoverageReportsRangeAndLegacyBoundary() {
        store.upsert("600008", List.of(
            indPublished("2024-03-31", "2024-04-20"),
            indPublished("2024-06-30", "2024-08-20")));
        var coverage = store.replayCoverage();
        assertNotNull(coverage.replayFrom());
        assertNotNull(coverage.replayTo());
        assertTrue(coverage.codes() > 0);
        assertTrue(coverage.quarters() > 0);
        assertTrue(coverage.versions() > 0);
        assertTrue(coverage.toJson().containsKey("completeHistory"));
        assertEquals(1, store.replayCoverage("600008").codes());
        assertEquals(2, store.replayCoverage("600008").versions());
        assertFalse((Boolean) store.replayCoverage("999999").toJson().get("completeHistory"),
            "无版本数据不能声称历史完整");
    }

    @Test
    void latestFetchedAtTracksWrites() {
        assertTrue(store.latestFetchedAt("000001").isEmpty(), "未写入前应为空");
        store.upsert("000001", List.of(ind("2024-06-30", 5.0)));
        assertTrue(store.latestFetchedAt("000001").isPresent(), "写入后应有抓取时戳");
        assertEquals(1, store.count("000001"));
    }

    @Test
    void queryHistoryReturnsJsonlFormattedRows() {
        store.upsert("600000", List.of(ind("2024-06-30", 8.0), ind("2024-09-30", 9.0)));
        var history = store.queryHistory("600000", LocalDate.of(2024, 12, 30), 90, 5);
        assertEquals(2, history.size());
        assertTrue(history.get(0).startsWith("{"));
    }

    @Test
    void queryHistoryPreservesNullFields() {
        store.upsert("600001", List.of(new FundamentalsClient.FinIndicator(
            "2024-06-30", null, "季报",
            100.0, null, 10.0, null,
            null, null, null, null,
            null, null, null, null, null, null, null)));

        var history = store.queryHistory("600001", LocalDate.of(2024, 10, 1), 90, 5);
        assertEquals(1, history.size());
        assertTrue(history.get(0).contains("\"grossMargin\":null"));
        assertTrue(history.get(0).contains("\"eps\":null"));
        assertFalse(history.get(0).contains("\"grossMargin\":0"));
    }

    @Test
    void queryHistoryUsesActualPublishDateWhenAvailable() {
        store.upsert("600002", List.of(indPublished("2024-09-30", "2024-10-15")));
        assertTrue(store.latestHasPublishDate("600002"));

        assertTrue(store.queryHistory("600002", LocalDate.of(2024, 10, 14), 90, 5).isEmpty(),
            "公告日前不应看到财务数据");
        var visible = store.queryHistory("600002", LocalDate.of(2024, 10, 15), 90, 5);
        assertEquals(1, visible.size());
        assertTrue(visible.get(0).contains("\"publishDate\":\"2024-10-15\""));
    }

    @Test
    void queryRowsByCodeReturnsLatestPerReportDateForAllCodes() {
        store.upsert("600010", List.of(indPublishedEps("2024-09-30", "2024-10-15", 1.0)));
        store.upsert("600010", List.of(indPublishedEps("2024-09-30", "2024-11-20", 2.0)));
        store.upsert("600011", List.of(indPublishedEps("2024-09-30", "2024-10-15", 3.0)));
        var all = store.queryRowsByCode();
        assertNotNull(all.get("600010"));
        assertEquals(1, all.get("600010").size(), "同一报告期应只保留最新可见修订");
        assertEquals(2.0, all.get("600010").get(0).eps().doubleValue(), 1e-9);
        assertEquals(3.0, all.get("600011").get(0).eps().doubleValue(), 1e-9);
    }
}
