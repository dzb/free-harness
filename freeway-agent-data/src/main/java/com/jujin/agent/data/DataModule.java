package com.jujin.agent.data;

import com.jujin.agent.data.adapter.*;
import com.jujin.agent.data.db.AnnouncementsCache;
import com.jujin.agent.data.db.ConsensusCache;
import com.jujin.agent.data.db.DataBackfillService;
import com.jujin.agent.data.db.DataCollector;
import com.jujin.agent.data.db.DataMigrator;
import com.jujin.agent.data.db.DataReadinessChecker;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.db.FundamentalsCache;
import com.jujin.agent.data.db.TickFlowKlineBackfill;
import com.jujin.agent.data.db.FundFlowCache;

import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.NewsCache;
import com.jujin.agent.data.db.SectorCache;
import com.jujin.agent.data.db.JsonlCacheBase;
import com.jujin.agent.data.db.SectorCollector;
import com.jujin.agent.data.handler.DataHandlers;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.flow.FlowDriverDefault;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.*;
import com.jujin.freeway.ioc.extension.Contributions;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Market data module — IoC bindings + Route contributions.
 * Routes with dependencies use {@code Route.get(path, Handler.class)}
 * → container auto-constructs and injects.
 */
public final class DataModule implements ModuleEx {

    private static final Logger LOG = LoggerFactory.getLogger(DataModule.class);
    private static final LocalTime COLLECT_TIME = LocalTime.of(15, 30);

    @Override
    public void bind(Binder b) {
        var appDir = Path.of(System.getProperty("user.home"), ".freeway-agent");

        // DbModule 由 SPI 自动加载 (META-INF/services/...ModuleEx)
        // H2 默认配置在 AgentConfigLoader + AgentApp 中提供

        // ── IoC bindings ──────────────────────────────────────
        b.bind(Path.class).id("appDir").to(appDir);
        b.bind(FinDataStore.class).to(FinDataStore.class);
        b.bind(HttpGateway.class).to(DefaultHttpGateway.class);   // 共享 HTTP 传输(单例、无状态)
        b.bind(KlineStore.class).to(KlineStore.class);
        b.bind(DataMigrator.class).to(DataMigrator.class);
        b.bind(WatchlistStore.class).to(WatchlistStore.class);
        b.bind(StockInfoIndex.class).to(StockInfoIndex.class);
        b.bind(StockInfoEnricher.class).to(StockInfoEnricher.class);
        b.bind(AlertService.class).to(AlertService.class);
        b.bind(DataFeed.class).to(DataFeed.class);
        b.bind(DataService.class).to(DataService.class);
        b.bind(MootdxClient.class).to(MootdxClient.class);
        b.bind(TencentQuoteClient.class).to(TencentQuoteClient.class);
        b.bind(TickFlowClient.class).to(TickFlowClient.class);
        b.bind(FundamentalsClient.class).to(FundamentalsClient.class);
        b.bind(QuoteService.class).to(QuoteServiceImpl.class);
        b.bind(UsQuoteClient.class).to(UsQuoteClient.class);
        b.bind(HkQuoteClient.class).to(HkQuoteClient.class);
        b.bind(UsKLineClient.class).to(UsKLineClient.class);
        b.bind(HkKLineClient.class).to(HkKLineClient.class);
        b.bind(BaiduKLineClient.class).to(BaiduKLineClient.class);

        // Virtual-thread FlowDriver — enables true DAG parallelism (analysts, debates)
        b.contribute(com.jujin.freeway.flow.FlowDriver.class).add("default",
            new com.jujin.freeway.flow.FlowDriverDefault(null,
                Executors.newVirtualThreadPerTaskExecutor()));
        b.bind(NewsClient.class).to(NewsClient.class);
        b.bind(FundFlowClient.class).to(FundFlowClient.class);
        b.bind(DataCollector.class).to(DataCollector.class);
        b.bind(DataBackfillService.class).to(DataBackfillService.class);
        b.bind(DataReadinessChecker.class).to(DataReadinessChecker.class);
        b.bind(com.jujin.agent.data.MarketStockListService.class).to(com.jujin.agent.data.MarketStockListService.class);
        b.bind(com.jujin.agent.data.bootstrap.MarketDataBootstrapService.class).to(com.jujin.agent.data.bootstrap.MarketDataBootstrapService.class);

        // ── Cache/store bindings (shared singletons for adapters) ──
        b.bind(NewsCache.class).to(NewsCache.class);

        b.bind(FundFlowCache.class).to(FundFlowCache.class);
        b.bind(SectorCache.class).to(SectorCache.class);
        b.bind(AnnouncementsCache.class).to(AnnouncementsCache.class);
        b.bind(ConsensusCache.class).to(ConsensusCache.class);
        b.bind(CailianPressClient.class).to(CailianPressClient.class);
        b.bind(SignalDataClient.class).to(SignalDataClient.class);
        b.bind(SectorCollector.class).to(SectorCollector.class);
        b.bind(SectorAccelerationService.class).to(SectorAccelerationService.class);
        b.bind(SectorDerivedService.class).to(SectorDerivedService.class);
        b.bind(SectorRSService.class).to(SectorRSService.class);
        b.bind(FundamentalsRefreshService.class).to(FundamentalsRefreshService.class);
        b.bind(CninfoClient.class).to(CninfoClient.class);
        b.bind(InfowayClient.class).to(InfowayClient.class);
        b.bind(FuyaoClient.class).to(FuyaoClient.class);
        b.bind(WebhookClient.class).to(WebhookClient.class);

        // ── Adapters — contribute order = fallback priority ──
        // add(Class) auto-instantiates via container, resolving @Inject constructors
        Contributions<SourceAdapter> a = b.contribute(SourceAdapter.class);
        a.add(TencentQuoteAdapter.class);
        a.add(SinaQuoteAdapter.class);
        a.add(DbKLineAdapter.class);
        a.add(TickFlowKLineAdapter.class);
        a.add(SinaKLineAdapter.class);
        a.add(YahooKLineAdapter.class);
        a.add(MootdxKLineAdapter.class);
        a.add(BaiduKLineAdapter.class);
        a.add(CailianPressNewsAdapter.class);
        a.add(NewsCacheAdapter.class);
        a.add(FundamentalsCacheAdapter.class);
        a.add(TickFlowAdapter.class);
        a.add(EastMoneyNewsAdapter.class);
        a.add(GubaSentimentAdapter.class);
        a.add(EastMoneyFundamentalsAdapter.class);
        a.add(FundFlowAdapter.class);
        a.add(VolumePriceFundFlowAdapter.class);  // 降级: K线价量推导（东财 push2 不可用时兜底）
        a.add(SignalDataAdapter.class);
        a.add(CninfoAnnouncementAdapter.class);
        a.add(InfowayFundamentalsAdapter.class);
        a.add(InfowayMarketSentimentAdapter.class);
        a.add(FuyaoDataAdapter.class);

        // ═══════════════════════════════════════════════════════
        // Routes — Class-based (container injects dependencies)
        // ═══════════════════════════════════════════════════════

        var r = b.contribute(Route.class);

        // CN
        r.add(Route.get("/api/quote/{code}", DataHandlers.CnQuote.class));
        r.add(Route.get("/api/quotes/batch", DataHandlers.CnBatchQuote.class));
        r.add(Route.get("/api/quote/{code}/kline", DataHandlers.CnKLine.class));
        r.add(Route.get("/api/screen", DataHandlers.Screen.class));
        r.add(Route.post("/api/data/collect", DataHandlers.DataCollect.class));
        r.add(Route.get("/api/data/stats", DataHandlers.DataStats.class));
        r.add(Route.get("/api/data/freshness", DataHandlers.DataFreshness.class));
        r.add(Route.get("/api/sectors/trend", DataHandlers.SectorTrend.class));
        r.add(Route.get("/api/sectors/acceleration", DataHandlers.SectorAcceleration.class));

        // Alerts
        r.add(Route.get("/api/alerts", DataHandlers.AlertsList.class));
        r.add(Route.post("/api/alerts", DataHandlers.AlertsAdd.class));
        r.add(Route.get("/api/alerts/remove", DataHandlers.AlertsRemove.class));

        // Watchlist
        r.add(Route.get("/api/watchlist/{market}", DataHandlers.WatchlistGet.class));
        r.add(Route.post("/api/watchlist/{market}", DataHandlers.WatchlistSave.class));

        // US
        r.add(Route.get("/api/us/quote/{ticker}", DataHandlers.UsQuote.class));
        r.add(Route.get("/api/us/quotes/batch", DataHandlers.UsBatchQuote.class));
        r.add(Route.get("/api/us/watchlist", DataHandlers.UsWatchlist.class));
        r.add(Route.get("/api/us/kline/{ticker}", DataHandlers.UsKLine.class));
        r.add(Route.get("/api/cn/indicator/{code}/{name}", DataHandlers.CnIndicator.class));
        r.add(Route.get("/api/us/indicator/{ticker}/{name}", DataHandlers.UsIndicator.class));

        // HK
        r.add(Route.get("/api/hk/quote/{code}", DataHandlers.HkQuote.class));
        r.add(Route.get("/api/hk/quotes/batch", DataHandlers.HkBatchQuote.class));
        r.add(Route.get("/api/hk/watchlist", DataHandlers.HkWatchlist.class));
        r.add(Route.get("/api/hk/kline/{code}", DataHandlers.HkKLine.class));
        r.add(Route.get("/api/hk/indicator/{code}/{name}", DataHandlers.HkIndicator.class));

        // Data Backfill
        r.add(Route.post("/api/data/backfill", DataHandlers.BackfillStart.class));
        r.add(Route.get("/api/data/backfill/progress", DataHandlers.BackfillStatus.class));
        r.add(Route.delete("/api/data/backfill", DataHandlers.BackfillStop.class));

        // Data Readiness
        r.add(Route.get("/api/data/readiness", DataHandlers.ReadinessStatus.class));

        // ═══════════════════════════════════════════════════════
        // Runtime Hooks
        // ═══════════════════════════════════════════════════════

        // Warm-up — stock name index is fast, keep synchronous (needed by search API immediately).
        // Data collection is deferred to a virtual thread so the HTTP server can start serving
        // without waiting for mootdx TCP connections. Only checks stocks stale >1 day.
        b.contribute(RuntimeHook.class).add("data.warmup", new RuntimeHook() {
            @Override public void start(Container c) {
                c.get(StockInfoIndex.class).ensureLoaded();
                c.get(StockInfoEnricher.class).warmup();
                // Initialize FinDataStore + migrate JSONL → SQLite
                try { c.get(FinDataStore.class); LOG.info("FinDataStore ready"); }
                catch (Exception e) { LOG.warn("FinDataStore failed", e); }
                try {
                    var migrator = c.get(DataMigrator.class);
                    int n = migrator.migrateFundamentals();
                    LOG.info("DataMigrator: {} fundamentals rows migrated", n);
                } catch (Exception e) {
                    LOG.warn("DataMigration skipped: {}", e.toString());
                }
                // 缓存 → SQLite 后端桥接
                try {
                    var db = c.get(FinDataStore.class);
                    c.get(FundamentalsCache.class).setDbStore(db);
                    c.get(FundamentalsCache.class).preloadAll();
                    c.get(NewsCache.class).setDbStore(db);
                    c.get(NewsCache.class).preloadAll();
                    c.get(FundFlowCache.class).setDbStore(db);
                    c.get(FundFlowCache.class).preloadAll();
                } catch (Exception e) { LOG.warn("SQLite cache setup: {}", e.toString()); }
                Thread.ofVirtual().name("data-warmup").start(() -> {
                    try {
                        c.get(DataCollector.class).collectIfStale(1);
                    } catch (Exception e) {
                        LOG.warn("Warm-up collect failed: {}", e.getMessage());
                    }
                    // Also try collecting sector snapshots (daily, best-effort)
                    int sectorCount = 0;
                    try {
                        sectorCount = c.get(SectorCollector.class).collectAll();
                    } catch (Exception e) {
                        LOG.debug("Sector warm-up skipped: {}", e.getMessage());
                    }
                    // Fallback: Derive sector data from component stock prices (no push2 dependency)
                    if (sectorCount < 50) {
                        try {
                            int d = c.get(SectorDerivedService.class).deriveAndStore();
                            if (d > 0) LOG.info("Warm-up derived {} sector entries from stock prices", d);
                        } catch (Exception e) {
                            LOG.debug("Sector derived warm-up skipped: {}", e.getMessage());
                        }
                    }
                });
            }
        }).after("app.events");

        // Infoway enrichment — fills missing ROE/margins after warmup
        b.bind(InfowayDataEnricher.class).to(InfowayDataEnricher.class);
        b.contribute(RuntimeHook.class).add("data.infoway-enrich", new RuntimeHook() {
            @Override public void start(Container c) {
                Thread.ofVirtual().name("infoway-enrich").start(() ->
                    c.get(InfowayDataEnricher.class).enrich());
            }
        }).after("data.warmup");

        // Scheduled collect + alerts
        b.contribute(RuntimeHook.class).add("data.scheduler", new RuntimeHook() {
            private java.util.concurrent.ScheduledExecutorService exec;

            @Override public void start(Container c) {
                exec = Executors.newSingleThreadScheduledExecutor();
                exec.scheduleAtFixedRate(() -> {
                    try {
                        int n = c.get(DataCollector.class).collectAll();
                        LOG.info("Auto-collected {} K-line bars", n);
                        // Collect sector performance snapshots (daily)
                        try {
                            int s = c.get(SectorCollector.class).collectAll();
                            LOG.info("Auto-collected {} sector entries", s);
                        } catch (Exception e) {
                            LOG.warn("Sector collection failed: {}", e.getMessage());
                        }
                        var triggered = c.get(AlertService.class)
                            .check(c.get(TencentQuoteClient.class));
                        for (var a : triggered) {
                            String msg = "预警: " + a.name() + "(" + a.code() + ")"
                                + a.direction() + " " + a.targetPrice();
                            c.get(EventBus.class).publish(
                                new AgentEvent.PriceAlert(a.code(), a.name(),
                                    a.direction(), a.targetPrice(), msg));
                            c.get(WebhookClient.class).send("价格预警: " + a.name()
                                + "(" + a.code() + ") " + a.direction() + " " + a.targetPrice());
                        }
                    } catch (Exception e) {
                        LOG.warn("Scheduled task failed: {}", e.getMessage());
                    }
                }, delayTo(COLLECT_TIME), 60, TimeUnit.MINUTES);
            }

            @Override public void stop(Container c) {
                if (exec != null) exec.shutdownNow();
            }
        }).after("data.warmup");

        // Flush and close async JSONL cache writers on shutdown
        b.contribute(RuntimeHook.class).add("data.cache.shutdown", new RuntimeHook() {
            @Override public void start(Container c) {}
            @Override public void stop(Container c) {
                closeCache(c, NewsCache.class);
                closeCache(c, FundFlowCache.class);
                closeCache(c, SectorCache.class);
                closeCache(c, AnnouncementsCache.class);
                closeCache(c, ConsensusCache.class);
            }
            private void closeCache(Container c, Class<? extends JsonlCacheBase> type) {
                try {
                    c.get(type).close();
                } catch (Exception e) {
                    LOG.warn("Failed to close {}: {}", type.getSimpleName(), e.getMessage());
                }
            }
        }).after("data.scheduler");
    }

    private static long delayTo(LocalTime target) { return TimeUtils.minutesUntil(target); }
}
