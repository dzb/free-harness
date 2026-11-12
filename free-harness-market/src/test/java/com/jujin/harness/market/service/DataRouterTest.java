package com.jujin.harness.market.service;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.collector.DataCollector;
import com.jujin.harness.market.store.FinDataStore;
import com.jujin.harness.market.store.KlineStore;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R1/R2 验收：决策矩阵 LOCAL_HIT/STALE/MISSING × topic（120d 季报阈值）、
 * ensure 防护与叙事性分支。
 */
class DataRouterTest {

    private static Database db;
    private static KlineStore klines;
    private static FinDataStore fin;
    private static DataRouter router;

    @TempDir
    static Path dir;

    @BeforeAll
    static void setUp() {
        db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("t.db") + "?busy_timeout=10000", "sa", ""));
        klines = new KlineStore(db, new com.jujin.harness.market.store.AdjustmentFactorStore(db));
        fin = new FinDataStore(db);
        router = new DataRouter(klines, fin, null, null,
            new NewsCache(dir), new FundFlowCache(dir), null);
    }

    @AfterAll
    static void tearDown() { db.close(); }

    @Test
    void missingWhenNoData() {
        var d = router.decide("600999", DataRouter.Topic.KLINE);
        assertEquals(DataRouter.Status.MISSING, d.status());
        assertEquals(DataRouter.Path.COLLECT, d.path());
        var f = router.decide("600999", DataRouter.Topic.FUNDAMENTALS);
        assertEquals(DataRouter.Status.MISSING, f.status());
        var n = router.decide("600999", DataRouter.Topic.NEWS);
        assertEquals(DataRouter.Status.MISSING, n.status());
    }

    /** 测试用最小 bar。 */
    private record Bar(LocalDate date) implements com.jujin.harness.market.KLineBar {
        public java.math.BigDecimal open() { return java.math.BigDecimal.TEN; }
        public java.math.BigDecimal high() { return java.math.BigDecimal.TEN; }
        public java.math.BigDecimal low() { return java.math.BigDecimal.TEN; }
        public java.math.BigDecimal close() { return java.math.BigDecimal.TEN; }
        public long volume() { return 1000; }
    }

    private void seedKline(String code, LocalDate date) {
        klines.upsert(List.of(new Bar(date)), code);
    }

    @Test
    void localHitWhenFresh() {
        seedKline("600100", LocalDate.now());
        var d = router.decide("600100", DataRouter.Topic.KLINE);
        assertEquals(DataRouter.Status.LOCAL_HIT, d.status());
        assertEquals(DataRouter.Path.LOCAL, d.path());
    }

    @Test
    void staleWhenBeyondThreshold() {
        seedKline("600200", LocalDate.now().minusDays(5));
        var d = router.decide("600200", DataRouter.Topic.KLINE);
        assertEquals(DataRouter.Status.STALE, d.status());
        assertTrue(d.advice().contains("补采") || d.advice().contains("增量"));
    }

    @Test
    void fundamentalsStaleBeyondQuarter() {
        // 150 天前的发布期 → STALE（季报阈值 120 天，含发布延迟余量）
        fin.upsert("600300", List.of(ind(LocalDate.now().minusDays(150))));
        var d = router.decide("600300", DataRouter.Topic.FUNDAMENTALS);
        assertEquals(DataRouter.Status.STALE, d.status());
        // 30 天前 → LOCAL_HIT
        fin.upsert("600300", List.of(ind(LocalDate.now().minusDays(30))));
        assertEquals(DataRouter.Status.LOCAL_HIT,
            router.decide("600300", DataRouter.Topic.FUNDAMENTALS).status());
    }

    private static com.jujin.harness.market.client.FundamentalsClient.FinIndicator ind(LocalDate d) {
        return new com.jujin.harness.market.client.FundamentalsClient.FinIndicator(
            d.toString(), d.plusDays(15).toString(), "Q",
            1e9, 0.1, 1e8, 0.1, 0.3, 0.1, 0.12, 0.05, 1.5, 9.0, 0.4, 1.8, 0.5, 2e9, 1.5e9);
    }

    @Test
    void fundFlowDecision() {
        var d = router.decide("600999", DataRouter.Topic.FUND_FLOW);
        assertEquals(DataRouter.Status.MISSING, d.status());
        assertEquals(DataRouter.Path.COLLECT, d.path());
    }

    @Test
    void ensureKlineBusyPreCheckPath() {
        // collector=null → isCollecting 预检跳过 → collectOne NPE 防护路径返回失败建议而非异常
        assertDoesNotThrow(() -> {
            var d = router.ensure("600999", DataRouter.Topic.KLINE);
            assertTrue(d.advice().contains("采集失败") || d.advice().contains("繁忙"));
        });
    }

    @Test
    void ensureWithNullCollectorReturnsAdviceNotThrow() {
        // collector=null（测试构造）→ KLINE ensure 走 NPE 防护路径返回建议而非异常
        assertDoesNotThrow(() -> router.ensure("600999", DataRouter.Topic.KLINE));
    }

    @Test
    void narrativeEnsureWithNullDataFeedKeepsDecision() throws Exception {
        // dataFeed=null（测试构造）→ NEWS/FUND_FLOW ensure 返回原决策 + DataFeed 不可用提示
        var d = router.ensure("600999", DataRouter.Topic.NEWS);
        assertEquals(DataRouter.Status.MISSING, d.status());
        assertTrue(d.advice().contains("DataFeed 不可用"));
        var ff = router.ensure("600999", DataRouter.Topic.FUND_FLOW);
        assertTrue(ff.advice().contains("DataFeed 不可用"));
    }

    @Test
    void decideAllCoversEveryTopic() {
        var all = router.decideAll("600999");
        assertEquals(4, all.size());
        assertTrue(all.stream().allMatch(d -> d.advice() != null && !d.advice().isBlank()));
    }
}
