package com.jujin.agent.data;

import com.jujin.agent.data.adapter.*;
import com.jujin.agent.data.db.AnnouncementsCache;
import com.jujin.agent.data.db.ConsensusCache;
import com.jujin.agent.data.db.DataCollector;
import com.jujin.agent.data.db.FundFlowCache;
import com.jujin.agent.data.db.FundamentalsCache;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.NewsCache;
import com.jujin.agent.data.db.SectorCache;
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

        // ── IoC bindings ──────────────────────────────────────
        b.bind(Path.class).id("appDir").to(appDir);
        b.bind(KlineStore.class).to(KlineStore.class);
        b.bind(WatchlistStore.class).to(WatchlistStore.class);
        b.bind(StockNameIndex.class).to(StockNameIndex.class);
        b.bind(AlertService.class).to(AlertService.class);
        b.bind(DataFeed.class).to(c -> new DataFeed(
            c.extension(SourceAdapter.class)));
        b.bind(DataService.class).to(DataService.class);
        b.bind(MootdxClient.class).to(MootdxClient.class);
        b.bind(TencentQuoteClient.class).to(TencentQuoteClient.class);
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
        b.bind(XueqiuClient.class).to(XueqiuClient.class);
        b.bind(DataCollector.class).to(c -> new DataCollector(
            c.get(MootdxClient.class), c.get(KlineStore.class),
            c.get(WatchlistStore.class)));
        b.bind(com.jujin.agent.data.MarketStockListService.class).to(com.jujin.agent.data.MarketStockListService.class);
        b.bind(com.jujin.agent.data.bootstrap.MarketDataBootstrapService.class).to(com.jujin.agent.data.bootstrap.MarketDataBootstrapService.class);

        // ── Cache/store bindings (shared singletons for adapters) ──
        b.bind(NewsCache.class).to(c -> new NewsCache(
            c.get(Path.class, "appDir")));
        b.bind(FundamentalsCache.class).to(c -> new FundamentalsCache(
            c.get(Path.class, "appDir")));
        b.bind(FundFlowCache.class).to(c -> new FundFlowCache(
            c.get(Path.class, "appDir")));
        b.bind(SectorCache.class).to(c -> new SectorCache(
            c.get(Path.class, "appDir")));
        b.bind(AnnouncementsCache.class).to(c -> new AnnouncementsCache(
            c.get(Path.class, "appDir")));
        b.bind(ConsensusCache.class).to(c -> new ConsensusCache(
            c.get(Path.class, "appDir")));
        b.bind(CailianPressClient.class).to(CailianPressClient.class);
        b.bind(SignalDataClient.class).to(SignalDataClient.class);
        b.bind(SectorCollector.class).to(c -> new SectorCollector(
            c.get(SectorCache.class), c.get(SignalDataClient.class)));
        b.bind(CninfoClient.class).to(CninfoClient.class);
        b.bind(InfowayClient.class).to(InfowayClient.class);
        b.bind(FuyaoClient.class).to(FuyaoClient.class);

        // ── Adapters — contribute order = fallback priority ──
        // add(Class) auto-instantiates via container, resolving @Inject constructors
        Contributions<SourceAdapter> a = b.contribute(SourceAdapter.class);
        a.add(TencentQuoteAdapter.class);
        a.add(SinaQuoteAdapter.class);
        a.add(DbKLineAdapter.class);
        a.add(SinaKLineAdapter.class);
        a.add(YahooKLineAdapter.class);
        a.add(MootdxKLineAdapter.class);
        a.add(CailianPressNewsAdapter.class);
        a.add(NewsCacheAdapter.class);
        a.add(FundamentalsCacheAdapter.class);
        a.add(EastMoneyNewsAdapter.class);
        a.add(XueqiuSentimentAdapter.class);
        a.add(GubaSentimentAdapter.class);
        a.add(EastMoneyFundamentalsAdapter.class);
        a.add(FundFlowAdapter.class);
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

        // ═══════════════════════════════════════════════════════
        // Runtime Hooks
        // ═══════════════════════════════════════════════════════

        // Warm-up — stock name index is fast, keep synchronous (needed by search API immediately).
        // Data collection is deferred to a virtual thread so the HTTP server can start serving
        // without waiting for mootdx TCP connections. Only checks stocks stale >1 day.
        b.contribute(RuntimeHook.class).add("data.warmup", new RuntimeHook() {
            @Override public void start(Container c) {
                c.get(StockNameIndex.class).ensureLoaded();
                Thread.ofVirtual().name("data-warmup").start(() -> {
                    try {
                        c.get(DataCollector.class).collectIfStale(1);
                    } catch (Exception e) {
                        LOG.warn("Warm-up collect failed: {}", e.getMessage());
                    }
                });
            }
        }).after("app.events");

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
                            WebhookClient.send("价格预警: " + a.name()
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
    }

    private static long delayTo(LocalTime target) { return TimeUtils.minutesUntil(target); }
}
