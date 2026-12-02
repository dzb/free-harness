package com.jujin.harness.market.store;

import com.jujin.harness.market.client.NewsClient;
import com.jujin.harness.market.DataFeed;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.model.DataRequest;
import com.jujin.harness.market.spi.SourceAdapter;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.Freeway;
import com.jujin.freeway.ioc.ModuleEx;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * CachedDataReader cache-or-fetch 语义测试（真实 H2 + 临时目录 + 记录型适配器）：
 * 新鲜命中/过期触发抓取/回放模式禁止 live-fetch/searchCache TTL/resolveAll 去重。
 */
class CachedDataReaderTest {

    private static final String CODE = "600519";

    @TempDir
    Path dir;

    private Database db;
    private Container container;
    private CachedDataReader store;
    private RecordingAdapter recorder;

    /** 记录 fetch 调用、按需返回数据的适配器 — 验证新鲜度是否触发实时抓取。 */
    static class RecordingAdapter implements SourceAdapter {
        final CopyOnWriteArrayList<String> calls = new CopyOnWriteArrayList<>();
        @Override public String name() { return "test-rec"; }
        @Override public Set<DataTopic> topics() { return Set.of(DataTopic.KLINE_DAILY); }
        @Override public Set<Market> markets() { return Set.of(Market.CN); }
        @Override public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
            calls.add(topic.name());
            return List.of();
        }
    }

    static class TestModule implements ModuleEx {
        private final Database db;
        private final Path appDir;
        private final SourceAdapter recorder;
        TestModule(Database db, Path appDir, SourceAdapter recorder) {
            this.db = db; this.appDir = appDir; this.recorder = recorder;
        }
        @Override public void bind(Binder b) {
            b.bind(Path.class).id("appDir").to(c -> appDir);
            b.bind(Database.class).to(c -> db);
            b.bind(KLineStore.class).to(KLineStore.class);
            b.bind(AdjustmentFactorStore.class).to(AdjustmentFactorStore.class);
            b.bind(FundamentalsStore.class).to(FundamentalsStore.class);
            b.bind(NewsCache.class).to(NewsCache.class);
            b.bind(FundFlowCache.class).to(FundFlowCache.class);
            b.bind(DataFeed.class).to(DataFeed.class);
            b.bind(CachedDataReader.class).to(CachedDataReader.class);
            b.contribute(SourceAdapter.class).add(recorder);
        }
    }

    @BeforeEach
    void setUp() {
        String url = "jdbc:sqlite:" + java.nio.file.Path.of(
            System.getProperty("java.io.tmpdir"), "lds-" + System.nanoTime() + ".db")
            + "?busy_timeout=10000";
        db = Database.create(PoolConfig.defaults(url, "sa", ""));
        recorder = new RecordingAdapter();
        container = Freeway.create(new TestModule(db, dir, recorder));
        store = container.get(CachedDataReader.class);
    }

    @AfterEach
    void tearDown() {
        container.close();
        db.close();
    }

    private void seedNews(LocalDate date) {
        var newsCache = container.get(NewsCache.class);
        newsCache.append(CODE, List.of(
            new NewsClient.NewsArticle("标题", "正文", "eastmoney", date, "http://x")), date);
    }

    private void seedKline(LocalDate date) {
        var ks = container.get(KLineStore.class);
        ks.upsert(List.of(new KLineStore.Bar(date, new BigDecimal("10"), new BigDecimal("11"),
            new BigDecimal("9"), new BigDecimal("10.5"), 1000L, new BigDecimal("1e4"))),
            CODE, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
    }

    @Test
    void freshPersistentCacheServedWithoutLiveFetch() {
        seedNews(LocalDate.now());
        var session = store.newSession(CODE, Market.CN, null);
        var items = store.query(session, DataRequest.of(DataTopic.NEWS, DataRequest.Freshness.NEWS_CYCLE));
        assertFalse(items.isEmpty(), "新鲜的持久缓存应直接命中");
        assertTrue(items.get(0).content().contains("标题"));
        assertTrue(recorder.calls.isEmpty(), "命中新鲜缓存不应触发实时抓取");
    }

    @Test
    void staleCacheTriggersLiveFetchThenFallsBack() {
        seedKline(LocalDate.now().minusDays(100));
        var session = store.newSession(CODE, Market.CN, null);
        var items = store.query(session, DataRequest.of(DataTopic.KLINE_DAILY, DataRequest.Freshness.DAILY));
        assertFalse(items.isEmpty(), "过期数据应回退返回本地缓存");
        assertTrue(recorder.calls.contains("KLINE_DAILY"), "过期缓存应触发实时抓取尝试");
    }

    @Test
    void replayModeNeverFetchesLive() {
        seedKline(LocalDate.now().minusDays(100));
        var session = store.newSession(CODE, Market.CN, LocalDate.now().minusDays(50));
        var items = store.query(session, DataRequest.of(DataTopic.KLINE_DAILY, DataRequest.Freshness.DAILY));
        assertTrue(recorder.calls.isEmpty(), "回放模式禁止 live-fetch（防止未来数据泄漏）");
        // asOf 窗口内应能读到历史 K 线
        assertFalse(items.isEmpty());
    }

    @Test
    void sessionCachesAcrossQueries() {
        seedNews(LocalDate.now());
        var session = store.newSession(CODE, Market.CN, null);
        store.query(session, DataRequest.of(DataTopic.NEWS, DataRequest.Freshness.NEWS_CYCLE));
        store.query(session, DataRequest.of(DataTopic.NEWS, DataRequest.Freshness.NEWS_CYCLE));
        assertTrue(recorder.calls.isEmpty());
        assertEquals(1, session.resolvedCount(), "同主题只解析一次");
    }

    @Test
    void searchCachePerKeyAndTtl() {
        store.putSearchCache(CODE, "value", "role1", "q1", Market.CN, "结果1", 30);
        store.putSearchCache(CODE, "value", "role1", "q2", Market.CN, "结果2", 5);
        assertEquals("结果1", store.querySearchCache(CODE, "value", "role1", "q1", Market.CN));
        assertEquals("结果2", store.querySearchCache(CODE, "value", "role1", "q2", Market.CN));
        assertNull(store.querySearchCache(CODE, "value", "role1", "q3", Market.CN), "未写入的 key 应为 null");
    }

    @Test
    void resolveAllDedupsTopics() {
        seedNews(LocalDate.now());
        var session = store.newSession(CODE, Market.CN, null);
        var results = store.resolveAll(session, List.of(
            DataRequest.of(DataTopic.NEWS, DataRequest.Freshness.NEWS_CYCLE),
            DataRequest.of(DataTopic.NEWS, DataRequest.Freshness.DAILY),
            DataRequest.of(DataTopic.FINANCIALS, DataRequest.Freshness.FUNDAMENTAL)));
        assertEquals(2, results.size(), "重复 topic 应去重");
        assertTrue(results.containsKey(DataTopic.NEWS));
        assertFalse(results.get(DataTopic.NEWS).isEmpty());
    }
}
