package com.jujin.harness.data;

import com.jujin.harness.data.adapter.BaiduKLineAdapter;
import com.jujin.harness.data.adapter.CailianPressNewsAdapter;
import com.jujin.harness.data.adapter.CninfoAnnouncementAdapter;
import com.jujin.harness.data.adapter.ConceptBlocksAdapter;
import com.jujin.harness.data.adapter.DbKLineAdapter;
import com.jujin.harness.data.adapter.EastMoneyFundamentalsAdapter;
import com.jujin.harness.data.adapter.EastMoneyNewsAdapter;
import com.jujin.harness.data.adapter.FundamentalsCacheAdapter;
import com.jujin.harness.data.adapter.FundFlowAdapter;
import com.jujin.harness.data.adapter.GubaSentimentAdapter;
import com.jujin.harness.data.adapter.HiThinkKLineAdapter;
import com.jujin.harness.data.adapter.HiThinkQuoteAdapter;
import com.jujin.harness.data.adapter.HiThinkSignalAdapter;
import com.jujin.harness.data.adapter.NewsCacheAdapter;
import com.jujin.harness.data.adapter.SignalDataAdapter;
import com.jujin.harness.data.adapter.TencentQuoteAdapter;
import com.jujin.harness.data.adapter.VolumePriceFundFlowAdapter;
import com.jujin.harness.data.bootstrap.MarketDataBootstrapService;
import com.jujin.harness.data.client.BaiduKLineClient;
import com.jujin.harness.data.client.CailianPressClient;
import com.jujin.harness.data.client.CninfoClient;
import com.jujin.harness.data.client.FundamentalsClient;
import com.jujin.harness.data.client.FundFlowClient;
import com.jujin.harness.data.client.HiThinkClient;
import com.jujin.harness.data.client.NewsClient;
import com.jujin.harness.data.client.SignalDataClient;
import com.jujin.harness.data.client.TencentKLineClient;
import com.jujin.harness.data.client.TencentQuoteClient;
import com.jujin.harness.data.client.TickFlowClient;
import com.jujin.harness.data.db.AnnouncementsCache;
import com.jujin.harness.data.db.ConsensusCache;
import com.jujin.harness.data.db.DataBackfillService;
import com.jujin.harness.data.db.DataCollector;
import com.jujin.harness.data.db.DataReadinessChecker;
import com.jujin.harness.data.db.FinDataStore;
import com.jujin.harness.data.db.FundFlowCache;
import com.jujin.harness.data.db.IndexKLineCollector;
import com.jujin.harness.data.db.IndexKlineStore;
import com.jujin.harness.data.db.JsonlCacheBase;
import com.jujin.harness.data.db.KlineStore;
import com.jujin.harness.data.db.NewsCache;
import com.jujin.harness.data.db.SectorCache;
import com.jujin.harness.data.db.SectorCollector;
import com.jujin.harness.data.handler.DataHandlers;
import com.jujin.harness.data.http.AgentHttpClient;
import com.jujin.harness.data.screener.MaGoldenCrossScreener;
import com.jujin.harness.data.screener.StockScreener;
import com.jujin.harness.data.service.AlertService;
import com.jujin.harness.data.service.DataService;
import com.jujin.harness.data.service.FundamentalsRefreshService;
import com.jujin.harness.data.service.MarketStockListService;
import com.jujin.harness.data.service.QuoteService;
import com.jujin.harness.data.service.SectorAccelerationService;
import com.jujin.harness.data.service.SectorDerivedService;
import com.jujin.harness.data.service.SectorRSService;
import com.jujin.harness.data.service.StockInfoEnricher;
import com.jujin.harness.data.service.StockInfoIndex;
import com.jujin.harness.data.db.AccountStore;
import com.jujin.harness.data.spi.SourceAdapter;
import com.jujin.harness.data.store.LocalDataStore;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.flow.FlowDriverDefault;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.*;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.freeway.ioc.extension.Contribution;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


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
        var appDir = com.jujin.harness.data.DataLayout.dataRoot();

        // DbModule 由 AgentApp 显式安装（非 SPI）。
        // DB 默认配置见 AgentApp.setDefault（SQLite + WAL）；application.properties
        // 刻意不放 freeway.db.*，以免打包默认值覆盖 config.json 的用户覆盖。

        // ── IoC bindings ──────────────────────────────────────
        b.bind(Path.class).id("appDir").to(c -> appDir);
        b.bind(FinDataStore.class).to(FinDataStore.class);
        b.bind(AgentHttpClient.class).to(AgentHttpClient.class);   // 统一 HTTP 门面（单例、无状态）
        b.bind(KlineStore.class).to(KlineStore.class);
        b.bind(com.jujin.harness.data.db.AdjustmentFactorStore.class).to(com.jujin.harness.data.db.AdjustmentFactorStore.class);
        b.bind(com.jujin.harness.data.db.AdjustmentFactorSyncService.class).to(com.jujin.harness.data.db.AdjustmentFactorSyncService.class);
        b.bind(com.jujin.harness.data.db.CorporateEventStore.class).to(com.jujin.harness.data.db.CorporateEventStore.class);
        b.bind(com.jujin.harness.data.db.CorporateEventSyncService.class).to(com.jujin.harness.data.db.CorporateEventSyncService.class);
        b.bind(com.jujin.harness.data.db.PeriodsRebuildService.class).to(com.jujin.harness.data.db.PeriodsRebuildService.class);
        b.bind(IndexKlineStore.class).to(IndexKlineStore.class);
        b.bind(IndexKLineCollector.class).to(IndexKLineCollector.class);
        // AccountDbManager 直收 accounts 目录（目录即注册表）——
        // 2026-11-07 摊平：users/ 层取消，accounts/{id}.db 在 dataRoot/accounts/
        b.bind(com.jujin.harness.data.db.AccountDbManager.class).to(c ->
            new com.jujin.harness.data.db.AccountDbManager(
                com.jujin.harness.data.DataLayout.accountsDir()));
        b.bind(com.jujin.harness.data.db.AgentDatabases.class)
            .to(com.jujin.harness.data.db.AgentDatabases.class);
        b.bind(AccountStore.class).to(AccountStore.class);
        b.bind(com.jujin.harness.data.db.BacktestRunStore.class).to(com.jujin.harness.data.db.BacktestRunStore.class);
        // 验证账本落 experiments.db（agent 级，非 market.db 非注册表）
        b.bind(com.jujin.harness.data.db.InvalidationTracker.class).to(c ->
            new com.jujin.harness.data.db.InvalidationTracker(
                c.get(com.jujin.harness.data.db.AgentDatabases.class).experiments()));
        b.bind(com.jujin.harness.data.memory.MemoryStore.class).to(com.jujin.harness.data.memory.MemoryStore.class);
        b.bind(com.jujin.harness.data.web.DocumentKnowledgeIndex.class).to(c ->
            new com.jujin.harness.data.web.DocumentKnowledgeIndex(c.get(Database.class)));
        b.bind(com.jujin.harness.data.web.WebToolsService.class).to(com.jujin.harness.data.web.WebToolsService.class);
        b.bind(com.jujin.harness.data.mcp.McpToolsService.class).to(com.jujin.harness.data.mcp.McpToolsService.class);

        // ── 能力池（Harness 持有物）+ 守卫调度 ──────────────────
        // 概念模型：Tool=ToolDef / Ability=领域本事 / Agent=AgentSpec 选择结果；
        // 能力池经 contribute 聚合，Agent 经 AbilityRegistry.resolve 取工具面，
        // 一切 LLM 工具调用经 ToolRuntime（权限裁决 + 循环守卫）。
        b.bind(com.jujin.harness.data.tools.PermissionEngine.class).to(c ->
            // 用户规则层（缺省空规则=不干预）；审批缺省语义在 Ability.autoAllow（单一真源）
            new com.jujin.harness.data.tools.PermissionEngine(
                java.util.List.of(), com.jujin.harness.data.tools.PermissionEngine.Decision.ALLOW));
        b.bind(com.jujin.harness.data.tools.ToolRuntime.class).to(com.jujin.harness.data.tools.ToolRuntime.class);
        b.contribute(com.jujin.harness.data.ability.Ability.class)
            .add(com.jujin.harness.data.service.MarketDataAbility.class);
        b.contribute(com.jujin.harness.data.ability.Ability.class)
            .add(com.jujin.harness.data.service.DataRouterAbility.class);
        b.contribute(com.jujin.harness.data.ability.Ability.class)
            .add(com.jujin.harness.data.memory.MemoryAbility.class);
        b.contribute(com.jujin.harness.data.ability.Ability.class)
            .add(com.jujin.harness.data.web.WebResearchAbility.class);
        b.contribute(com.jujin.harness.data.ability.Ability.class)
            .add(com.jujin.harness.data.mcp.McpExternalAbility.class);
        b.contribute(com.jujin.harness.data.ability.Ability.class)
            .add(com.jujin.harness.data.service.QuotesAbility.class);
        b.contribute(com.jujin.harness.data.ability.Ability.class)
            .add(com.jujin.harness.data.db.PortfolioAbility.class);
        b.contribute(com.jujin.harness.data.ability.Ability.class)
            .add(com.jujin.harness.data.db.InvalidationAbility.class);
        b.bind(com.jujin.harness.data.ability.AbilityRegistry.class).to(com.jujin.harness.data.ability.AbilityRegistry.class);
        b.bind(com.jujin.harness.data.ability.AnalysisAbilityRegistry.class).to(com.jujin.harness.data.ability.AnalysisAbilityRegistry.class);
        b.bind(StockInfoIndex.class).to(StockInfoIndex.class);
        b.bind(StockInfoEnricher.class).to(StockInfoEnricher.class);
        b.bind(AlertService.class).to(AlertService.class);
        b.bind(DataFeed.class).to(DataFeed.class);
        b.bind(DataService.class).to(DataService.class);
        b.bind(LocalDataStore.class).to(LocalDataStore.class);
        b.bind(TencentQuoteClient.class).to(TencentQuoteClient.class);
        b.bind(TencentKLineClient.class).to(TencentKLineClient.class);
        b.bind(FundamentalsClient.class).to(FundamentalsClient.class);
        b.bind(QuoteService.class).to(QuoteService.class);
        b.bind(BaiduKLineClient.class).to(BaiduKLineClient.class);
        b.bind(TickFlowClient.class).to(TickFlowClient.class);
        b.bind(StockScreener.class).id("maGoldenCross").to(MaGoldenCrossScreener.class);

        // Virtual-thread FlowDriver — enables true DAG parallelism (analysts, debates).
        // Overrides the built-in "default" driver (same id is intentional) only to swap
        // the executor. Deferred factory form: the container is handed over at drain,
        // so `@name` task resolution works through container bindings (a null container
        // here would fail every task lookup at first eval — the old !marker table needed
        // no container, `@name` does).
        b.contribute(com.jujin.freeway.flow.FlowDriver.class).add("default",
            c -> new com.jujin.freeway.flow.FlowDriverDefault(c,
                mdcPropagating()));
        b.bind(NewsClient.class).to(NewsClient.class);
        b.bind(FundFlowClient.class).to(FundFlowClient.class);
        b.bind(DataCollector.class).to(DataCollector.class);
        b.bind(DataBackfillService.class).to(DataBackfillService.class);
        b.bind(DataReadinessChecker.class).to(DataReadinessChecker.class);
        b.bind(com.jujin.harness.data.service.MarketStockListService.class).to(com.jujin.harness.data.service.MarketStockListService.class);
        b.bind(com.jujin.harness.data.bootstrap.MarketDataBootstrapService.class).to(com.jujin.harness.data.bootstrap.MarketDataBootstrapService.class);
        b.bind(com.jujin.harness.data.bootstrap.FirstBootInitializer.class).to(com.jujin.harness.data.bootstrap.FirstBootInitializer.class);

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
        b.bind(HiThinkClient.class).to(HiThinkClient.class);
        b.bind(WebhookClient.class).to(WebhookClient.class);

        // ── Adapters — contribute order = fallback priority ──
        // add(Class) auto-instantiates via container, resolving @Inject constructors
        Contribution<SourceAdapter> a = b.contribute(SourceAdapter.class);
        a.add(TencentQuoteAdapter.class);
        a.add(DbKLineAdapter.class);
        // a.add(TickFlowKLineAdapter.class); // requires API key
        a.add(BaiduKLineAdapter.class);
        a.add(CailianPressNewsAdapter.class);
        a.add(NewsCacheAdapter.class);
        a.add(FundamentalsCacheAdapter.class);
        a.add(EastMoneyNewsAdapter.class);
        a.add(GubaSentimentAdapter.class);
        a.add(EastMoneyFundamentalsAdapter.class);
        a.add(FundFlowAdapter.class);
        a.add(VolumePriceFundFlowAdapter.class);  // 降级: K线价量推导（东财 push2 不可用时兜底）
        a.add(ConceptBlocksAdapter.class);    // 东财概念板块归属（替代已废 Fuyao）
        a.add(SignalDataAdapter.class);
        a.add(HiThinkSignalAdapter.class);    // 同花顺官方龙虎榜+异动（cred 8，正常时压过东财）
        a.add(HiThinkQuoteAdapter.class);     // CN 行情替补（腾讯挂时兜底，cred 8）
        a.add(HiThinkKLineAdapter.class);     // CN 日线读取替补（本地库缺数据/腾讯封禁兜底）
        a.add(CninfoAnnouncementAdapter.class);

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
        r.add(Route.get("/api/data/factors/{code}", DataHandlers.FactorEvents.class));
        r.add(Route.post("/api/data/factors/{code}", DataHandlers.FactorEvents.class));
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

        // Indicators (CN only — 港股/美股接口已移除)
        r.add(Route.get("/api/cn/indicator/{code}/{name}", DataHandlers.CnIndicator.class));

        // Data Backfill
        r.add(Route.post("/api/data/backfill", DataHandlers.BackfillStart.class));
        r.add(Route.get("/api/data/backfill/progress", DataHandlers.BackfillStatus.class));
        r.add(Route.delete("/api/data/backfill", DataHandlers.BackfillStop.class));

        // 周/月线存量重建（派生逻辑修复后的一次性全量自愈入口）
        r.add(Route.post("/api/data/periods/rebuild", DataHandlers.PeriodsRebuild.class));
        r.add(Route.get("/api/data/periods/rebuild", DataHandlers.PeriodsRebuild.class));

        // Data Readiness
        r.add(Route.get("/api/data/readiness", DataHandlers.ReadinessStatus.class));
        r.add(Route.get("/api/data/coverage", DataHandlers.Coverage.class));
        r.add(Route.post("/api/data/events/sync", DataHandlers.EventSync.class));
        r.add(Route.get("/api/data/events/audit", DataHandlers.EventAudit.class));
        r.add(Route.post("/api/data/events/import", DataHandlers.EventsImport.class));

        // ═══════════════════════════════════════════════════════
        // Runtime Hooks
        // ═══════════════════════════════════════════════════════

        // 启动即应用 config.json 的 ratelimit.* 参数到全局限流器（在 warmup 采集之前）。
        // class 式 contribution → 容器自动构造 RateLimitApplier 并注入 @Value 参数。
        // afterIfPresent 而非 after：app.events 由 app 层（AppModule）拥有，本模块并不携带它，
        // 而 1.5.6 起 after() 的未知 id 是启动期硬失败（Extension.validateOrdering），
        // 单独安装 DataModule 的组合会直接起不来。分层引用一律用条件形式。
        b.contribute(RuntimeHook.class).add(RateLimitApplier.class).afterIfPresent("app.events");
        b.bind(HiThinkCalendarSync.class).to(HiThinkCalendarSync.class);
        b.contribute(RuntimeHook.class).add(HiThinkCalendarSync.class);

        // Warm-up — stock name index is fast, keep synchronous (needed by search API immediately).
        // Data collection is deferred to a virtual thread so the HTTP server can start serving
        // without waiting for mootdx TCP connections. Only checks stocks stale >1 day.
        b.contribute(RuntimeHook.class).add("data.warmup", new RuntimeHook() {
            @Override public void start(Container c) {
                c.get(StockInfoIndex.class).ensureLoaded();
                c.get(StockInfoEnricher.class).warmup();
                seedUniverse(c);
                if (Boolean.getBoolean("freeway.data.warmup.skip")) {
                    LOG.info("Data warm-up collection skipped by freeway.data.warmup.skip");
                    return;
                }
                Thread.ofVirtual().name("data-warmup").start(() -> {
                    // Benchmark index K-lines first — 只有几只，先行拉取，
                    // 避免被全市场采集的限流队列饿死
                    // 首次自举 — 发布包落地时库是空的，没有这一步批量评分恒为 0 只、
                    // 评分榜与诊断面都是空的。与 K 线采集<b>并行</b>：基本面走东财、
                    // K 线走腾讯/百度，不同源不同限流器；串行会让首启等待数小时
                    // （腾讯被封时全市场 K 线单跑就要几小时）。
                    // 注意：本类只跑 fundamentals/news/fundflow/announcements —— 不跑
                    // 回填自己的 kline 阶段，否则会与下面 DataCollector 同码双写。
                    Thread.ofVirtual().name("first-boot-init").start(() -> {
                        try {
                            c.get(com.jujin.harness.data.bootstrap.FirstBootInitializer.class)
                                .initializeIfEmpty();
                        } catch (Exception e) {
                            LOG.warn("First-boot init failed: {}", e.getMessage());
                        }
                    });
                    try {
                        c.get(IndexKLineCollector.class).collectAll();
                    } catch (Exception e) {
                        LOG.debug("Index warm-up skipped: {}", e.getMessage());
                    }
                    try {
                        c.get(DataCollector.class).collectIfStale(1);
                    } catch (Exception e) {
                        LOG.warn("Warm-up collect failed: {}", e.getMessage());
                    }
                    // 启动补采: 全市场落后最近交易日则后台追平(进程错过 15:30 的自愈路径)
                    if (!"false".equalsIgnoreCase(System.getProperty("freeway.data.catchupOnStart", "true"))) {
                        try {
                            c.get(DataCollector.class).catchUpAllMarketsIfStale();
                        } catch (Exception e) {
                            LOG.warn("Startup catch-up check failed: {}", e.getMessage());
                        }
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
        }).afterIfPresent("app.events");

        // Scheduled collect + alerts — 审计 2026-09：旧实现把"收盘采集"挂 60min fixed-rate，
        // 实际全天候每小时跑一遍全市场采集+板块+指数（与 SchedulerModule 15:30 任务重复），
        // 且 fixed-rate 相位随长任务永久漂移、Error 会静默杀死后续全部周期。
        // 现拆两种节律：采集 = 每日 15:30 自排程（fixed-delay 重对齐墙钟）；告警 = 每小时。
        b.contribute(RuntimeHook.class).add("data.scheduler", new RuntimeHook() {
            private java.util.concurrent.ScheduledExecutorService exec;

            @Override public void start(Container c) {
                exec = Executors.newSingleThreadScheduledExecutor(r -> {
                    var t = new Thread(r, "data-scheduler");
                    t.setDaemon(true);
                    return t;
                });

                Runnable dailyCollect = new Runnable() {
                    @Override public void run() {
                        try {
                            int n = c.get(DataCollector.class).collectAllMarkets();
                            LOG.info("Auto-collected {} K-line bars", n);
                            try {
                                int s = c.get(SectorCollector.class).collectAll();
                                LOG.info("Auto-collected {} sector entries", s);
                            } catch (Exception e) {
                                LOG.warn("Sector collection failed: {}", e.getMessage());
                            }
                            try {
                                int ix = c.get(IndexKLineCollector.class).collectAll();
                                if (ix > 0) LOG.info("Auto-collected {} index bars", ix);
                            } catch (Exception e) {
                                LOG.warn("Index collection failed: {}", e.getMessage());
                            }
                        } catch (Throwable t) {
                            LOG.warn("Scheduled collect failed: {}", DataUtils.errorMessage(t));
                        } finally {
                            exec.schedule(this, delayTo(COLLECT_TIME), TimeUnit.MINUTES);
                        }
                    }
                };
                exec.schedule(dailyCollect, delayTo(COLLECT_TIME), TimeUnit.MINUTES);

                Runnable alertCheck = new Runnable() {
                    @Override public void run() {
                        try {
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
                        } catch (Throwable t) {
                            LOG.warn("Alert check failed: {}", DataUtils.errorMessage(t));
                        } finally {
                            exec.schedule(this, 60, TimeUnit.MINUTES);
                        }
                    }
                };
                exec.schedule(alertCheck, 60, TimeUnit.MINUTES);
            }

            @Override public void stop(Container c) {
                if (exec != null) exec.shutdownNow();
            }
        }).after("data.warmup");

        // Flush and close async JSONL cache writers on shutdown
        b.contribute(RuntimeHook.class).add("data.feed.shutdown", new RuntimeHook() {
            @Override public void start(Container c) {}
            @Override public void stop(Container c) {
                try { c.get(DataFeed.class).shutdown(); } catch (Exception ignored) { }
            }
        }).after("data.scheduler");

        b.contribute(RuntimeHook.class).add("data.cache.shutdown", new RuntimeHook() {
            @Override public void start(Container c) {}
            @Override public void stop(Container c) {
                // 账号库连接先关（EBUSY 教训：未关句柄卡文件删除）
                try { c.get(AccountStore.class).closeAccountDbs(); }
                catch (Exception ignored) { }
                try { c.get(com.jujin.harness.data.db.AgentDatabases.class).close(); }
                catch (Exception ignored) { }
                // MCP stdio 子进程必须先杀，否则 JVM 退出会挂住等子进程
                try { c.get(com.jujin.harness.data.mcp.McpToolsService.class).close(); }
                catch (Exception ignored) { }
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

    /**
     * FlowDriver 执行器包装（审计 F-28）：把提交线程的 MDC 快照传播到任务线程。
     * DAG fork 的分支任务由此继承 code/market/diagId — 全链路日志归因成立，
     * LLM token 记账也得以按 run 归集（{@code LlmClientDefault} 依赖 diagId）。
     */
    /**
     * 采集域（universe）自举 — 用已加载的股票索引把全市场灌进 universe。
     *
     * <p><b>为什么需要</b>：universe 是"采集/评分/盘前刷新/事件因子"的消费面，但历史上唯一的
     * 填充路径是 {@code MarketStockListService.syncToWatchlist}，它读 {@code stocks-cn.txt}
     * —— 那个文件从来没有写入方（仓库里零 writer），于是 universe 新版永远是空表。老部署里
     * 之所以有 13 只票，是历史 JSON 迁移进来的残留（旧 WatchlistStore 把"用户自选"当成了
     * 采集域），不是自举结果。空/残缺 universe 的后果：盘前基本面刷新跑 0 只、每日事件因子
     * 同步跑 0 只、手动"全量"补采只补 0 只、屏幕筛选/批量快照全空。
     *
     * <p><b>为什么是"按覆盖率补齐"而不是"空表才播种"</b>：老部署的 13 只不是用户有意收窄
     * （没有任何 API 能缩小 universe，account_watchlist 才是用户自选），而是迁移残留，
     * 所以必须能自愈。阈值取 90%：与既有 {@code MarketStockListService.checkAndSync}
     * （同样是 90%，但从未被调用过）保持同一判据。
     *
     * <p>只增不删：补进缺失代码，保留已有行（用户经 API 加进来的也不会丢）。
     */
    private static void seedUniverse(Container c) {
        if ("false".equalsIgnoreCase(System.getProperty("freeway.data.universe.autoseed", "true"))) return;
        try {
            var accounts = c.get(AccountStore.class);
            var index = c.get(StockInfoIndex.class).allCnCodes();
            if (index.isEmpty()) {
                LOG.warn("Universe 自举跳过 — 股票索引为空（东财/新浪均不可达）");
                return;
            }
            var current = accounts.universe();
            long covered = index.stream().filter(current::contains).count();
            double coverage = 100.0 * covered / index.size();
            if (coverage >= 90.0) {
                LOG.debug("Universe 自举跳过 — 覆盖率 {}% ({}/{}), 阈值 90%",
                    String.format("%.1f", coverage), covered, index.size());
                return;
            }
            accounts.universeAdd(index);
            LOG.info("Universe 自举完成: {} 只 CN 股票（此前 {} 只，覆盖率 {}%）"
                + " — 采集/评分/盘前刷新/事件因子消费面",
                index.size(), current.size(), String.format("%.1f", coverage));
        } catch (Exception e) {
            LOG.warn("Universe 自举失败: {}", e.getMessage());
        }
    }

    private static java.util.concurrent.ExecutorService mdcPropagating() {
        var delegate = Executors.newVirtualThreadPerTaskExecutor();
        return new java.util.concurrent.AbstractExecutorService() {
            @Override public void execute(Runnable command) {
                var snap = DiagnosticContext.snapshot();
                delegate.execute(() -> {
                    DiagnosticContext.restore(snap);
                    try {
                        command.run();
                    } finally {
                        DiagnosticContext.clear();
                    }
                });
            }
            @Override public void shutdown() { delegate.shutdown(); }
            @Override public java.util.List<Runnable> shutdownNow() { return delegate.shutdownNow(); }
            @Override public boolean isShutdown() { return delegate.isShutdown(); }
            @Override public boolean isTerminated() { return delegate.isTerminated(); }
            @Override public boolean awaitTermination(long timeout, java.util.concurrent.TimeUnit unit)
                    throws InterruptedException {
                return delegate.awaitTermination(timeout, unit);
            }
        };
    }
}
