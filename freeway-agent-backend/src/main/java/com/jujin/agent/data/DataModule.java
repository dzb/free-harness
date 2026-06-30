package com.jujin.agent.data;

import com.jujin.agent.data.db.DataCollector;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.handler.DataHandlers;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.*;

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
            c.extension(com.jujin.agent.data.spi.SourceAdapter.class)));
        b.bind(MootdxClient.class).to(MootdxClient.class);
        b.bind(TencentQuoteClient.class).to(TencentQuoteClient.class);
        b.bind(QuoteService.class).to(QuoteServiceImpl.class);
        b.bind(UsQuoteClient.class).to(UsQuoteClient.class);
        b.bind(HkQuoteClient.class).to(HkQuoteClient.class);
        b.bind(UsKLineClient.class).to(UsKLineClient.class);
        b.bind(HkKLineClient.class).to(HkKLineClient.class);
        b.bind(BaiduKLineClient.class).to(BaiduKLineClient.class);
        b.bind(FundamentalsClient.class).to(FundamentalsClient.class);
        b.bind(DataCollector.class).to(c -> new DataCollector(
            c.get(MootdxClient.class), c.get(KlineStore.class),
            new HashSet<>(c.get(WatchlistStore.class).load(Market.CN))));

        // ── Cache/store instances for adapters ──────────────────
        var klineStore = new KlineStore(appDir);
        var newsCache = new com.jujin.agent.data.db.NewsCache(appDir);
        var fundamentalsCache = new com.jujin.agent.data.db.FundamentalsCache(appDir);
        var fundFlowCache = new com.jujin.agent.data.db.FundFlowCache(appDir);

        // ── Adapters — contribute order = fallback priority ──
        var adapters = b.contribute(
            com.jujin.agent.data.spi.SourceAdapter.class);
        adapters.add("tencent-quote", new com.jujin.agent.data.adapter.TencentQuoteAdapter());
        adapters.add("sina-quote", new com.jujin.agent.data.adapter.SinaQuoteAdapter());
        adapters.add("db-kline", new com.jujin.agent.data.adapter.DbKLineAdapter());
        adapters.add("sina-kline", new com.jujin.agent.data.adapter.SinaKLineAdapter(klineStore));
        adapters.add("yahoo-kline", new com.jujin.agent.data.adapter.YahooKLineAdapter(klineStore));
        adapters.add("mootdx-kline", new com.jujin.agent.data.adapter.MootdxKLineAdapter(klineStore));
        adapters.add("cailian-news", new com.jujin.agent.data.adapter.CailianPressNewsAdapter(newsCache));
        adapters.add("news-cache", new com.jujin.agent.data.adapter.NewsCacheAdapter());
        adapters.add("fundamentals-cache", new com.jujin.agent.data.adapter.FundamentalsCacheAdapter());
        adapters.add("eastmoney-news", new com.jujin.agent.data.adapter.EastMoneyNewsAdapter(newsCache));
        adapters.add("xueqiu-sentiment", new com.jujin.agent.data.adapter.XueqiuSentimentAdapter(newsCache));
        adapters.add("guba-sentiment", new com.jujin.agent.data.adapter.GubaSentimentAdapter(newsCache));
        adapters.add("eastmoney-fundamentals", new com.jujin.agent.data.adapter.EastMoneyFundamentalsAdapter(fundamentalsCache));
        adapters.add("eastmoney-fundflow", new com.jujin.agent.data.adapter.FundFlowAdapter(fundFlowCache));
        adapters.add("eastmoney-signals", new com.jujin.agent.data.adapter.SignalDataAdapter());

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

        // Warm-up
        b.contribute(RuntimeHook.class).add("data.warmup", new RuntimeHook() {
            @Override public void start(Container c) {
                try {
                    c.get(MootdxClient.class).kline("600519", MootdxClient.Period.DAILY, 1);
                } catch (IOException ignored) {
                }
                try { c.get(DataCollector.class).collectAll(); } catch (Exception e) {
                    LOG.warn("Warm-up collect failed: {}", e.getMessage());
                }
                c.get(StockNameIndex.class).ensureLoaded();
            }
        });

        // Scheduled collect + alerts
        b.contribute(RuntimeHook.class).add("data.scheduler", new RuntimeHook() {
            private java.util.concurrent.ScheduledExecutorService exec;

            @Override public void start(Container c) {
                exec = Executors.newSingleThreadScheduledExecutor();
                exec.scheduleAtFixedRate(() -> {
                    try {
                        int n = c.get(DataCollector.class).collectAll();
                        LOG.info("Auto-collected {} K-line bars", n);
                        var triggered = c.get(AlertService.class)
                            .check(c.get(TencentQuoteClient.class));
                        for (var a : triggered) {
                            c.get(EventBus.class).publish("alert:" + a.code(),
                                "预警: " + a.name() + "(" + a.code() + ")"
                                + a.direction() + " " + a.targetPrice());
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
        });
    }

    private static long delayTo(LocalTime target) {
        LocalTime now = LocalTime.now();
        long mins = (target.toSecondOfDay() / 60) - (now.toSecondOfDay() / 60);
        return mins <= 0 ? mins + 24 * 60 : mins;
    }
}
