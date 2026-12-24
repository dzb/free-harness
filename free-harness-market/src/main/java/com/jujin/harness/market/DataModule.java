package com.jujin.harness.market;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.collector.AdjustmentFactorSyncService;
import com.jujin.harness.market.collector.CorporateEventSyncService;
import com.jujin.harness.market.collector.PeriodsRebuildService;
import com.jujin.harness.market.store.db.AccountDbManager;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.db.AppDatabases;
import com.jujin.harness.market.store.BacktestRunRepository;
import com.jujin.harness.market.store.CorporateEventStore;
import com.jujin.harness.market.store.InvalidationLedger;
import com.jujin.harness.market.ability.DataRouterAbility;
import com.jujin.harness.market.ability.MarketDataAbility;
import com.jujin.harness.market.ability.QuotesAbility;
import com.jujin.harness.market.store.PermissionRuleStore;

import com.jujin.harness.market.adapter.BaiduKLineAdapter;
import com.jujin.harness.market.adapter.CailianPressNewsAdapter;
import com.jujin.harness.market.adapter.CninfoAnnouncementAdapter;
import com.jujin.harness.market.adapter.ConceptBlocksAdapter;
import com.jujin.harness.market.adapter.DbKLineAdapter;
import com.jujin.harness.market.adapter.EastMoneyFundamentalsAdapter;
import com.jujin.harness.market.adapter.EastMoneyNewsAdapter;
import com.jujin.harness.market.adapter.FundamentalsCacheAdapter;
import com.jujin.harness.market.adapter.FundFlowAdapter;
import com.jujin.harness.market.adapter.GubaSentimentAdapter;
import com.jujin.harness.market.adapter.HiThinkKLineAdapter;
import com.jujin.harness.market.adapter.HiThinkQuoteAdapter;
import com.jujin.harness.market.adapter.HiThinkSignalAdapter;
import com.jujin.harness.market.adapter.NewsCacheAdapter;
import com.jujin.harness.market.adapter.SignalDataAdapter;
import com.jujin.harness.market.adapter.TencentQuoteAdapter;
import com.jujin.harness.market.adapter.VolumePriceFundFlowAdapter;
import com.jujin.harness.market.client.BaiduKLineClient;
import com.jujin.harness.market.client.CailianPressClient;
import com.jujin.harness.market.client.CninfoClient;
import com.jujin.harness.market.client.FundamentalsClient;
import com.jujin.harness.market.client.FundFlowClient;
import com.jujin.harness.market.client.HiThinkClient;
import com.jujin.harness.market.client.NewsClient;
import com.jujin.harness.market.client.SinaQuoteClient;
import com.jujin.harness.market.client.SignalDataClient;
import com.jujin.harness.market.client.TencentKLineClient;
import com.jujin.harness.market.client.TencentMinuteClient;
import com.jujin.harness.market.client.TencentQuoteClient;
import com.jujin.harness.market.minute.MinuteIngestService;
import com.jujin.harness.market.minute.MinuteSource;
import com.jujin.harness.market.minute.MinuteStore;
import com.jujin.harness.market.client.TickFlowClient;
import com.jujin.harness.market.cache.AnnouncementsCache;
import com.jujin.harness.market.cache.ConsensusCache;
import com.jujin.harness.market.collector.DataBackfillService;
import com.jujin.harness.market.collector.DataCollector;
import com.jujin.harness.market.service.DataReadinessService;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.collector.IndexKLineCollector;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.market.cache.JsonlCacheBase;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.cache.SectorCache;
import com.jujin.harness.market.collector.SectorCollector;
import com.jujin.harness.market.handler.DataOpsHandlers;
import com.jujin.harness.market.handler.FactorEventHandlers;
import com.jujin.harness.market.handler.MinuteHandlers;
import com.jujin.harness.market.handler.QuoteHandlers;
import com.jujin.harness.market.handler.SectorHandlers;
import com.jujin.harness.market.handler.WatchlistHandlers;
import com.jujin.harness.market.http.HttpClientFacade;
import com.jujin.harness.market.screener.MaGoldenCrossScreener;
import com.jujin.harness.market.screener.StockScreener;
import com.jujin.harness.market.service.AlertService;
import com.jujin.harness.market.service.MarketDataFacade;
import com.jujin.harness.market.service.FundamentalsRefreshService;
import com.jujin.harness.market.service.QuoteService;
import com.jujin.harness.market.service.ValuationService;
import com.jujin.harness.market.service.SectorAccelerationService;
import com.jujin.harness.market.service.SectorDerivedService;
import com.jujin.harness.market.service.SectorRSService;
import com.jujin.harness.market.service.StockInfoEnricher;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.spi.SourceAdapter;
import com.jujin.harness.market.notification.NotificationEvent;
import com.jujin.harness.market.store.CachedDataReader;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.*;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.freeway.ioc.extension.Contribution;
import java.nio.file.Path;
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

    @Override
    public void bind(Binder b) {
        // 审计 2026-11-18 P2-1：绑定 id 由 "appDir" 改名 "dataRoot"——旧名看着像 app 级
        // 目录，实际绑的是用户级 dataRoot()，新代码极易用错。app 级路径走 DataLayout.dataDir()。
        var dataRoot = com.jujin.harness.kernel.DataLayout.homeDir();

        // DbModule 由 AgentApp 显式安装（非 SPI）。
        // DB 默认配置见 AgentApp.setDefault（SQLite + WAL）；application.properties
        // 刻意不放 freeway.db.*，以免打包默认值覆盖 config.json 的用户覆盖。

        // ── IoC bindings ──────────────────────────────────────
        b.bind(Path.class).id("dataRoot").to(c -> dataRoot);
        b.bind(FundamentalsStore.class).to(c -> new FundamentalsStore(
            c.get(com.jujin.freeway.db.Database.class),
            c.get(com.jujin.harness.market.store.db.BatchReadPool.class)));
        b.bind(HttpClientFacade.class).to(HttpClientFacade.class);   // 统一 HTTP 门面（单例、无状态）
        b.bind(KLineStore.class).to(c -> new KLineStore(
            c.get(com.jujin.freeway.db.Database.class),
            c.get(com.jujin.harness.market.store.AdjustmentFactorStore.class),
            c.get(com.jujin.harness.market.store.db.BatchReadPool.class)));
        // 覆盖与缺口报告（/api/data/coverage + agent 工具 market_coverage 的共同真源）
        b.bind(com.jujin.harness.market.service.CoverageService.class)
            .to(com.jujin.harness.market.service.CoverageService.class);
        b.bind(com.jujin.harness.market.store.AdjustmentFactorStore.class).to(com.jujin.harness.market.store.AdjustmentFactorStore.class);
        // 共享只读连接池（2026-11-23 P0；2026-12-24 扩到 KLineStore/FundamentalsStore）：不与采集抢主 Database
        b.bind(com.jujin.harness.market.store.db.BatchReadPool.class)
            .to(com.jujin.harness.market.store.db.BatchReadPool.class);
        b.bind(com.jujin.harness.market.collector.AdjustmentFactorSyncService.class).to(com.jujin.harness.market.collector.AdjustmentFactorSyncService.class);
        // 分钟线（事后校验/诊断佐证）：文件存储 + 腾讯 mkline 源 + 采集服务
        b.bind(MinuteStore.class).to(c -> MinuteStore.fromEnvironment());
        b.bind(MinuteSource.class).to(TencentMinuteClient.class);
        b.bind(MinuteIngestService.class).to(MinuteIngestService.class);
        // 首启后台补数的「让路」信号（用户 ensure_data / request_collection 时打点）
        b.bind(com.jujin.harness.market.collector.UserActivitySignal.class)
            .to(com.jujin.harness.market.collector.UserActivitySignal.class);
        b.bind(com.jujin.harness.market.store.CorporateEventStore.class).to(com.jujin.harness.market.store.CorporateEventStore.class);
        b.bind(com.jujin.harness.market.store.ResearchReportStore.class)
            .to(com.jujin.harness.market.store.ResearchReportStore.class);
        b.bind(com.jujin.harness.market.store.MacroStore.class)
            .to(com.jujin.harness.market.store.MacroStore.class);
        b.bind(com.jujin.harness.market.collector.CorporateEventSyncService.class).to(com.jujin.harness.market.collector.CorporateEventSyncService.class);
        b.bind(com.jujin.harness.market.collector.PeriodsRebuildService.class).to(com.jujin.harness.market.collector.PeriodsRebuildService.class);
        b.bind(IndexKLineStore.class).to(IndexKLineStore.class);
        b.bind(com.jujin.harness.market.collector.IndexKLineCollector.class).to(com.jujin.harness.market.collector.IndexKLineCollector.class);
        // AccountDbManager 直收 accounts 目录（目录即注册表）——
        // 2026-11-07 摊平：users/ 层取消，accounts/{id}.db 在 dataRoot/accounts/
        b.bind(com.jujin.harness.market.store.db.AccountDbManager.class).to(c ->
            new com.jujin.harness.market.store.db.AccountDbManager(
                com.jujin.harness.kernel.DataLayout.accountsDir()));
        b.bind(com.jujin.harness.market.store.db.AppDatabases.class)
            .to(com.jujin.harness.market.store.db.AppDatabases.class);
        b.bind(AccountStore.class).to(AccountStore.class);
        b.bind(com.jujin.harness.market.store.UniverseHistoryStore.class)
            .to(com.jujin.harness.market.store.UniverseHistoryStore.class);
        b.bind(com.jujin.harness.market.service.UniverseSnapshotService.class)
            .to(com.jujin.harness.market.service.UniverseSnapshotService.class);
        b.bind(com.jujin.harness.market.store.BacktestRunRepository.class).to(com.jujin.harness.market.store.BacktestRunRepository.class);
        b.bind(com.jujin.harness.market.store.CalibrationProposalStore.class).to(com.jujin.harness.market.store.CalibrationProposalStore.class);
        // 验证账本落 experiments.db（agent 级，非 market.db 非注册表）
        b.bind(com.jujin.harness.market.store.InvalidationLedger.class).to(c ->
            new com.jujin.harness.market.store.InvalidationLedger(
                c.get(com.jujin.harness.market.store.db.AppDatabases.class).experiments()));
        // web/mcp/memory 的接线在 InfraModule（审计 2026-11-18 §6.1：独立 infra 模块）

        // ── 能力池（Harness 持有物）+ 守卫调度 ──────────────────
        // 概念模型：Tool=ToolDef / Ability=领域本事 / Agent=AgentSpec 选择结果；
        // 能力池经 contribute 聚合，Agent 经 AbilityRegistry.resolve 取工具面，
        // 一切 LLM 工具调用经 ToolRuntime（权限裁决 + 循环守卫）。
        // 用户规则层（permissions.json，WatchService 热重载；缺省空规则=不干预）。
        // 审批缺省语义在 Ability.autoAllow（单一真源）。
        b.bind(com.jujin.harness.market.store.PermissionRuleStore.class)
            .to(com.jujin.harness.market.store.PermissionRuleStore.class);
        b.bind(com.jujin.harness.agent.tool.PermissionEngine.class).to(c ->
            c.get(com.jujin.harness.market.store.PermissionRuleStore.class).engine());
        b.bind(com.jujin.harness.agent.tool.ToolRuntime.class).to(com.jujin.harness.agent.tool.ToolRuntime.class);
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.market.ability.MarketDataAbility.class);
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.market.ability.DataRouterAbility.class);
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.market.ability.QuotesAbility.class);
        // 艾古框架诊断工具（aigu_diagnose）— 与策略/BiasHunter 共用 AiguAssessment
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.market.ability.AiguDiagnosisAbility.class);
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.market.ability.FundamentalsAbility.class);
        // 卖方研报元数据（东财；只存元数据 + PDF 链接，不落全文）
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.market.ability.ResearchReportAbility.class);
        // 宏观核心序列（市场级；不进 per-code 数据路由）
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.market.ability.MacroAbility.class);
        // 两融余额/融资净买入 + 北向成交额（北向日净流入已停止披露）
        b.bind(com.jujin.harness.market.ability.MoneyFlowAbility.class)
            .to(com.jujin.harness.market.ability.MoneyFlowAbility.class);
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.market.ability.MoneyFlowAbility.class);
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.market.ability.PortfolioAbility.class);
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.market.ability.InvalidationAbility.class);
        // 全市场筛选（screen_stocks 工具 + GET /api/screen）——本地优先，不再拉全市场实时快照。
        // 显式 bind：HTTP handler 要 @Inject ScreenAbility（未绑定类型会 MissingBindingException）；
        // 它只依赖服务类，早构造无副作用（与 AbilityRegistry 的"过早固化"问题不同）。
        b.bind(com.jujin.harness.market.ability.ScreenAbility.class)
            .to(com.jujin.harness.market.ability.ScreenAbility.class);
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.market.ability.ScreenAbility.class);
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.market.ability.FundamentalScreenAbility.class);
        // 惰性 provider（审计 2026-11-13 E2E 实测）：AbilityRegistry 若在 bind 阶段直接
        // .to(Class)，HttpModule 解析 route handler 会过早实例化它——此时跨模块
        // （DiagnosisModule/BacktestModule）的 class contribution 尚未 realize，
        // registry 固化 8 组丢 3 组。provider 在首次 get（seal 后）才读 extension store，
        // 此时全量 11 组就绪。
        // 板块成分（get_sector_members）：板块代码表内存缓存 + 东财 clist 现取
        b.bind(com.jujin.harness.market.service.SectorMembersService.class)
            .to(com.jujin.harness.market.service.SectorMembersService.class);
        b.bind(com.jujin.harness.agent.ability.AbilityRegistry.class).to(c ->
            new com.jujin.harness.agent.ability.AbilityRegistry(
                () -> c.extension(com.jujin.harness.agent.ability.Ability.class).all()));
        b.bind(com.jujin.harness.agent.ability.AnalysisAbilityRegistry.class).to(c ->
            new com.jujin.harness.agent.ability.AnalysisAbilityRegistry(
                () -> c.extension(com.jujin.harness.agent.ability.AnalysisAbility.class).all()));
        b.bind(StockInfoIndex.class).to(StockInfoIndex.class);
        b.bind(StockInfoEnricher.class).to(StockInfoEnricher.class);
        b.bind(com.jujin.harness.market.store.IndustryHistoryStore.class)
            .to(com.jujin.harness.market.store.IndustryHistoryStore.class);
        b.bind(com.jujin.harness.market.store.StockEnrichmentStore.class)
            .to(com.jujin.harness.market.store.StockEnrichmentStore.class);
        b.bind(AlertService.class).to(AlertService.class);
        b.bind(DataFeed.class).to(DataFeed.class);
        b.bind(MarketDataFacade.class).to(MarketDataFacade.class);
        b.bind(CachedDataReader.class).to(CachedDataReader.class);
        b.bind(TencentQuoteClient.class).to(TencentQuoteClient.class);
        b.bind(SinaQuoteClient.class).to(SinaQuoteClient.class);
        b.bind(TencentKLineClient.class).to(TencentKLineClient.class);
        b.bind(FundamentalsClient.class).to(FundamentalsClient.class);
        b.bind(com.jujin.harness.market.client.EastmoneyResearchReportClient.class)
            .to(com.jujin.harness.market.client.EastmoneyResearchReportClient.class);
        b.bind(com.jujin.harness.market.client.EastmoneyMacroClient.class)
            .to(com.jujin.harness.market.client.EastmoneyMacroClient.class);
        b.bind(com.jujin.harness.market.client.MarginClient.class)
            .to(com.jujin.harness.market.client.MarginClient.class);
        b.bind(com.jujin.harness.market.client.NorthboundClient.class)
            .to(com.jujin.harness.market.client.NorthboundClient.class);
        b.bind(QuoteService.class).to(QuoteService.class);
        b.bind(ValuationService.class).to(ValuationService.class);
        b.bind(BaiduKLineClient.class).to(BaiduKLineClient.class);
        b.bind(TickFlowClient.class).to(TickFlowClient.class);
        b.bind(StockScreener.class).id("maGoldenCross").to(MaGoldenCrossScreener.class);

        // FlowDriver 执行器已移 AppModule（2026-11-19 S3-2：执行基础设施归 app 层，
        // 容器拥有的 FlowExecutor + stop 生命周期）。注意：FlowDriver@default 全容器
        // 只允许一个贡献者——再在本模块贡献会同 AppModule 撞 Duplicate id（钉 FlowDriverWiringTest）。
        b.bind(NewsClient.class).to(NewsClient.class);
        b.bind(FundFlowClient.class).to(FundFlowClient.class);
        b.bind(com.jujin.harness.market.collector.DataCollector.class).to(com.jujin.harness.market.collector.DataCollector.class);
        b.bind(DataBackfillService.class).to(DataBackfillService.class);
        b.bind(DataReadinessService.class).to(DataReadinessService.class);
        b.bind(com.jujin.harness.market.bootstrap.FirstBootInitializer.class).to(com.jujin.harness.market.bootstrap.FirstBootInitializer.class);

        // ── Cache/store bindings (shared singletons for adapters) ──
        b.bind(NewsCache.class).to(NewsCache.class);

        b.bind(FundFlowCache.class).to(FundFlowCache.class);
        b.bind(SectorCache.class).to(SectorCache.class);
        b.bind(AnnouncementsCache.class).to(AnnouncementsCache.class);
        b.bind(ConsensusCache.class).to(ConsensusCache.class);
        b.bind(CailianPressClient.class).to(CailianPressClient.class);
        b.bind(SignalDataClient.class).to(SignalDataClient.class);
        b.bind(com.jujin.harness.market.collector.SectorCollector.class).to(com.jujin.harness.market.collector.SectorCollector.class);
        b.bind(SectorAccelerationService.class).to(SectorAccelerationService.class);
        b.bind(SectorDerivedService.class).to(SectorDerivedService.class);
        b.bind(SectorRSService.class).to(SectorRSService.class);
        b.bind(FundamentalsRefreshService.class).to(FundamentalsRefreshService.class);
        b.bind(com.jujin.harness.market.service.DataAvailabilityRouter.class).to(com.jujin.harness.market.service.DataAvailabilityRouter.class);
        b.bind(CninfoClient.class).to(CninfoClient.class);
        b.bind(HiThinkClient.class).to(HiThinkClient.class);

        // ── Adapters — contribute order = fallback priority ──
        // add(Class) auto-instantiates via container, resolving @Inject constructors
        Contribution<SourceAdapter> a = b.contribute(SourceAdapter.class);
        a.addDeferred(TencentQuoteAdapter.class);
        a.addDeferred(DbKLineAdapter.class);
        a.addDeferred(BaiduKLineAdapter.class);
        a.addDeferred(CailianPressNewsAdapter.class);
        a.addDeferred(NewsCacheAdapter.class);
        a.addDeferred(FundamentalsCacheAdapter.class);
        a.addDeferred(EastMoneyNewsAdapter.class);
        a.addDeferred(GubaSentimentAdapter.class);
        a.addDeferred(EastMoneyFundamentalsAdapter.class);
        a.addDeferred(FundFlowAdapter.class);
        a.addDeferred(VolumePriceFundFlowAdapter.class);  // 降级: K线价量推导（东财 push2 不可用时兜底）
        a.addDeferred(ConceptBlocksAdapter.class);    // 东财概念板块归属（替代已废 Fuyao）
        a.addDeferred(SignalDataAdapter.class);
        a.addDeferred(HiThinkSignalAdapter.class);    // 同花顺官方龙虎榜+异动（cred 8，正常时压过东财）
        a.addDeferred(HiThinkQuoteAdapter.class);     // CN 行情替补（腾讯挂时兜底，cred 8）
        a.addDeferred(HiThinkKLineAdapter.class);     // CN 日线读取替补（本地库缺数据/腾讯封禁兜底）
        a.addDeferred(CninfoAnnouncementAdapter.class);

        // ═══════════════════════════════════════════════════════
        // Routes — Class-based (container injects dependencies)
        // ═══════════════════════════════════════════════════════

        var r = b.contribute(Route.class);

        // A10：行情库健康面——kline 查询失败计数（自启动累计）进 /healthz。
        // fail-open：有历史失败仍 ok（一次瞬时故障不该常驻 unhealthy），
        // 计数>0 时 detail 显式带出，排障时不再把"空数据"误读为"库坏了"或反之。
        b.contribute(com.jujin.freeway.http.filter.HealthCheck.class).add("market-store", () -> {
            long failures = KLineStore.queryFailureCount();
            String detail = "klineQueryFailures=" + failures + " db=" + DataLayout.marketDb();
            return failures > 0
                ? new com.jujin.freeway.http.HealthResult(true, detail + "（有查询失败——看 /api/data/stats 分辨空数据/故障）")
                : new com.jujin.freeway.http.HealthResult(true, detail);
        });

        // CN
        r.add(Route.get("/api/quote/{code}", QuoteHandlers.CnQuote.class));
        r.add(Route.get("/api/margin", com.jujin.harness.market.handler.MoneyFlowHandlers.Margin.class));
        r.add(Route.get("/api/northbound",
            com.jujin.harness.market.handler.MoneyFlowHandlers.Northbound.class));
        r.add(Route.get("/api/quotes/batch", QuoteHandlers.CnBatchQuote.class));
        r.add(Route.get("/api/quote/{code}/kline", QuoteHandlers.CnKLine.class));
        r.add(Route.get("/api/screen", QuoteHandlers.Screen.class));
        // 分钟线（读本地 / 覆盖 / 显式拉取）——事后校验与诊断佐证，不参与回测
        r.add(Route.get("/api/minute/{code}", MinuteHandlers.MinuteBars.class));
        r.add(Route.get("/api/minute/{code}/coverage", MinuteHandlers.Coverage.class));
        r.add(Route.post("/api/minute/{code}/fetch", MinuteHandlers.Fetch.class));
        r.add(Route.post("/api/data/collect", DataOpsHandlers.DataCollect.class));
        r.add(Route.get("/api/data/factors/{code}", FactorEventHandlers.FactorEvents.class));
        r.add(Route.post("/api/data/factors/{code}", FactorEventHandlers.FactorEvents.class));
        r.add(Route.get("/api/data/stats", DataOpsHandlers.DataStats.class));
        r.add(Route.get("/api/data/freshness", DataOpsHandlers.DataFreshness.class));
        r.add(Route.get("/api/sectors/trend", SectorHandlers.SectorTrend.class));
        r.add(Route.get("/api/sectors/acceleration", SectorHandlers.SectorAcceleration.class));

        // Alerts
        r.add(Route.get("/api/alerts", WatchlistHandlers.AlertsList.class));
        r.add(Route.post("/api/alerts", WatchlistHandlers.AlertsAdd.class));
        r.add(Route.get("/api/alerts/remove", WatchlistHandlers.AlertsRemove.class));

        // Watchlist
        r.add(Route.get("/api/watchlist/{market}", WatchlistHandlers.WatchlistGet.class));
        r.add(Route.post("/api/watchlist/{market}", WatchlistHandlers.WatchlistSave.class));

        // Indicators (CN only — 港股/美股接口已移除)
        r.add(Route.get("/api/cn/indicator/{code}/{name}", QuoteHandlers.CnIndicator.class));

        // Data Backfill
        r.add(Route.post("/api/data/backfill", DataOpsHandlers.BackfillStart.class));
        r.add(Route.get("/api/data/backfill/progress", DataOpsHandlers.BackfillStatus.class));
        r.add(Route.delete("/api/data/backfill", DataOpsHandlers.BackfillStop.class));

        // 周/月线存量重建（派生逻辑修复后的一次性全量自愈入口）
        r.add(Route.post("/api/data/periods/rebuild", DataOpsHandlers.PeriodsRebuild.class));
        r.add(Route.get("/api/data/periods/rebuild", DataOpsHandlers.PeriodsRebuild.class));
        // 覆盖账本一次性校正（绕过 KLineStore 直写 SQL 造成的滞后）
        r.add(Route.post("/api/data/coverage/rebuild", DataOpsHandlers.CoverageRebuild.class));

        // Data Readiness
        r.add(Route.get("/api/data/readiness", DataOpsHandlers.ReadinessStatus.class));
        r.add(Route.get("/api/data/coverage", FactorEventHandlers.Coverage.class));
        r.add(Route.post("/api/data/events/sync", FactorEventHandlers.EventSync.class));
        r.add(Route.get("/api/data/events/audit", FactorEventHandlers.EventAudit.class));
        r.add(Route.post("/api/data/events/import", FactorEventHandlers.EventsImport.class));

        // ═══════════════════════════════════════════════════════
        // Runtime Hooks
        // ═══════════════════════════════════════════════════════

        // 启动即应用 config.json 的 ratelimit.* 参数到全局限流器（在 warmup 采集之前）。
        // class 式 contribution → 容器自动构造 RateLimitApplier 并注入 @Symbol 参数。
        // afterIfPresent 而非 after：app.events 由 app 层（AppModule）拥有，本模块并不携带它，
        // 而 1.5.6 起 after() 的未知 id 是启动期硬失败（Extension.validateOrdering），
        // 单独安装 DataModule 的组合会直接起不来。分层引用一律用条件形式。
        b.contribute(RuntimeHook.class).addDeferred(RateLimitApplier.class).afterIfPresent("app.events");
        // 采集窗口地板（collect.kline.earliest）同样要在 warmup 采集之前灌进静态口径
        b.contribute(RuntimeHook.class).addDeferred(CollectSettingsApplier.class)
            .afterIfPresent("app.events");
        b.bind(HiThinkCalendarSync.class).to(HiThinkCalendarSync.class);
        b.contribute(RuntimeHook.class).addDeferred(HiThinkCalendarSync.class);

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
                    // 与回测互斥（同一 SQLite；采集事务会让回测查询被拒）。
                    if (!com.jujin.harness.kernel.DbActivityGuard.beginCollection(
                            java.time.Duration.ofMinutes(30))) {
                        LOG.warn("Data warm-up skipped: 回测/采集占用");
                        return;
                    }
                    try {
                    // Benchmark index K-lines first — 只有几只，先行拉取，
                    // 避免被全市场采集的限流队列饿死；首启就绪判定也需要它。
                    try {
                        c.get(com.jujin.harness.market.collector.IndexKLineCollector.class).collectAll();
                    } catch (Exception e) {
                        LOG.debug("Index warm-up skipped: {}", e.getMessage());
                    }
                    // 首启让路（docs/first-run.md §6 / 2026-11-19 首启实测）：
                    // 首启未完成时，下面的首次自举与全市场 K 线补齐会占住单飞的
                    // DataBackfillService 数小时，/setup 的「开始准备」永远 409。
                    // 让路后由 BackgroundBackfillService 在 ready 之后接管全量。
                    if (com.jujin.harness.market.collector.FirstRunGate.pending()) {
                        LOG.info("首启未完成 — 跳过首次自举/全市场 K 线补齐（ready 后由后台补数接管）");
                        return;
                    }
                    // 首次自举 — 发布包落地时库是空的，没有这一步批量评分恒为 0 只、
                    // 评分榜与诊断面都是空的。与 K 线采集<b>并行</b>：基本面走东财、
                    // K 线走腾讯/百度，不同源不同限流器；串行会让首启等待数小时
                    // （腾讯被封时全市场 K 线单跑就要几小时）。
                    // 注意：本类只跑 fundamentals/news/fundflow/announcements —— 不跑
                    // 回填自己的 kline 阶段，否则会与下面 com.jujin.harness.market.collector.DataCollector 同码双写。
                    Thread.ofVirtual().name("first-boot-init").start(() -> {
                        try {
                            c.get(com.jujin.harness.market.bootstrap.FirstBootInitializer.class)
                                .initializeIfEmpty();
                        } catch (Exception e) {
                            LOG.warn("First-boot init failed: {}", e.getMessage());
                        }
                    });
                    try {
                        c.get(com.jujin.harness.market.collector.DataCollector.class).collectIfStale(1);
                    } catch (Exception e) {
                        LOG.warn("Warm-up collect failed: {}", e.getMessage());
                    }
                    // 启动补采: 全市场落后最近交易日则后台追平(进程错过 15:30 的自愈路径)
                    if (!"false".equalsIgnoreCase(System.getProperty("freeway.data.catchupOnStart", "true"))) {
                        try {
                            c.get(com.jujin.harness.market.collector.DataCollector.class).catchUpAllMarketsIfStale();
                        } catch (Exception e) {
                            LOG.warn("Startup catch-up check failed: {}", e.getMessage());
                        }
                    }
                    // Also try collecting sector snapshots (daily, best-effort)
                    int sectorCount = 0;
                    try {
                        sectorCount = c.get(com.jujin.harness.market.collector.SectorCollector.class).collectAll();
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
                    } finally {
                        com.jujin.harness.kernel.DbActivityGuard.endCollection();
                    }
                });
            }
        }).afterIfPresent("app.events");

        // Scheduled collect + alerts — 审计 2026-09：旧实现把"收盘采集"挂 60min fixed-rate，
        // 实际全天候每小时跑一遍全市场采集+板块+指数（与 SchedulerModule 15:30 任务重复），
        // 且 fixed-rate 相位随长任务永久漂移、Error 会静默杀死后续全部周期。
        // 现拆两种节律：采集 = 每日 15:30 由 SchedulerModule 的墙钟 tick 触发；告警 = 每小时。
        // 深补暂停的启动恢复（2026-11-21）：进程被杀/重启后，磁盘进度 paused 且 pausedUntil
        // 已过 → 自动续跑一次（旧实现只在内存里安排定时器，重启后永远不跑）
        b.contribute(RuntimeHook.class).add("backfill.autoresume", new RuntimeHook() {
            @Override public void start(Container c) {
                try {
                    var svc = c.get(com.jujin.harness.market.collector.DataBackfillService.class);
                    var p = svc.loadProgress();
                    if (com.jujin.harness.market.collector.DataBackfillService
                            .shouldResumeOnStartup(p, System.currentTimeMillis())) {
                        LOG.info("[backfill] 磁盘进度为 paused 且已到期 → 启动自动续跑（{}）",
                            p.pausedUntil);
                        Thread.ofVirtual().name("backfill-startup-resume").start(() -> {
                            if (!com.jujin.harness.kernel.DbActivityGuard.beginCollection(
                                    java.time.Duration.ofMinutes(30))) {
                                LOG.warn("[backfill] 启动续跑让路：回测/采集占用");
                                return;
                            }
                            try {
                                svc.resumeDeep();
                            } catch (Throwable t) {
                                LOG.error("[backfill] 启动续跑失败", t);
                            } finally {
                                com.jujin.harness.kernel.DbActivityGuard.endCollection();
                            }
                        });
                    }
                } catch (Throwable t) {
                    LOG.warn("[backfill] 启动续跑检查失败: {}", t.getMessage());
                }
            }
        });

        b.contribute(RuntimeHook.class).add("data.scheduler", new RuntimeHook() {
            private java.util.concurrent.ScheduledExecutorService exec;

            @Override public void start(Container c) {
                exec = Executors.newSingleThreadScheduledExecutor(r -> {
                    var t = new Thread(r, "data-scheduler");
                    t.setDaemon(true);
                    return t;
                });

                Runnable alertCheck = new Runnable() {
                    @Override public void run() {
                        try {
                            var triggered = c.get(AlertService.class)
                                .check(c.get(com.jujin.harness.market.service.QuoteService.class));
                            for (var a : triggered) {
                                String msg = "预警: " + a.name() + "(" + a.code() + ")"
                                    + a.direction() + " " + a.targetPrice();
                                // 只发布事件；推送由 AppModule 的订阅方统一负责（旧实现在此
                                // 再 send 一次 → 价格预警发两条，2026-11-08 审计修正）
                                c.get(EventBus.class).publishEvent(
                                    new NotificationEvent.PriceAlert(a.code(), a.name(),
                                        a.direction(), a.targetPrice(), msg));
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
                try { c.get(com.jujin.harness.market.store.db.AppDatabases.class).close(); }
                catch (Exception ignored) { }
                try { c.get(com.jujin.harness.market.store.PermissionRuleStore.class).close(); }
                catch (Exception ignored) { }
                // 因子同步私有池（2026-11-20 隔离修复：不再共享主 Database）
                try { c.get(com.jujin.harness.market.collector.AdjustmentFactorSyncService.class).close(); }
                catch (Exception ignored) { }
                // 批量评分私有只读池（2026-11-23 P0：同源隔离）
                try { c.get(com.jujin.harness.market.store.db.BatchReadPool.class).close(); }
                catch (Exception ignored) { }
                // 共享 DuckDB 分析层 reader 连接（P1 生命周期）
                try { com.jujin.harness.market.analytics.DuckDbAnalyticsReader.shutdownAll(); }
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

    /**
     * 采集域（universe）自举 — 用已加载的股票索引把全市场灌进 universe。
     *
     * <p><b>为什么需要</b>：universe 是"采集/评分/盘前刷新/事件因子"的消费面；没有自举
     * 时它会是空表。空/残缺 universe 的后果：盘前基本面刷新跑 0 只、每日事件因子同步跑 0 只、
     * 手动"全量"补采只补 0 只、屏幕筛选/批量快照全空。
     *
     * <p><b>为什么是"按覆盖率补齐"而不是"空表才播种"</b>：老部署可能残留少量迁移遗留行
     * （旧 WatchlistStore 曾把"用户自选"当采集域），没有任何 API 能缩小 universe，
     * 所以必须能自愈。阈值取 90%（低于此值视为残缺，补齐到全量）。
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
                // 已完整也要落当日快照：否则只有 scheduler 跑过 pre_market 才有历史
                c.get(com.jujin.harness.market.service.UniverseSnapshotService.class).snapshotNow();
                return;
            }
            accounts.universeAdd(index);
            LOG.info("Universe 自举完成: {} 只 CN 股票（此前 {} 只，覆盖率 {}%）"
                + " — 采集/评分/盘前刷新/事件因子消费面",
                index.size(), current.size(), String.format("%.1f", coverage));
            // 前向快照：部署首日即开始积累 ST/名称历史，供后续回测做时点过滤
            c.get(com.jujin.harness.market.service.UniverseSnapshotService.class).snapshotNow();
        } catch (Exception e) {
            LOG.warn("Universe 自举失败: {}", e.getMessage());
        }
    }



}
