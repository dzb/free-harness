package com.jujin.harness.analysis;

import com.jujin.harness.analysis.handler.*;
import com.jujin.harness.analyst.AnalyseGraph;
import com.jujin.harness.analyst.LlmReadiness;
import com.jujin.harness.analyst.analyst.*;
import com.jujin.harness.analyst.analyst.AnalystFundamentals;
import com.jujin.harness.analyst.analyst.AnalystHotMoney;
import com.jujin.harness.analyst.analyst.AnalystLockup;
import com.jujin.harness.analyst.analyst.AnalystMarket;
import com.jujin.harness.analyst.analyst.AnalystNews;
import com.jujin.harness.analyst.analyst.AnalystPolicy;
import com.jujin.harness.analyst.analyst.AnalystSentiment;
import com.jujin.harness.analyst.analyst.AssumptionExtractor;
import com.jujin.harness.analyst.analyst.CatalystHunter;
import com.jujin.harness.analyst.dag.CompletenessGate;
import com.jujin.harness.analyst.dag.DiagnosisInterceptor;
import com.jujin.harness.analyst.dag.KEY;
import com.jujin.harness.analyst.dag.PipelineContract;
import com.jujin.harness.analyst.debate.*;
import com.jujin.harness.analyst.debate.DebateBullBear;
import com.jujin.harness.analyst.debate.DebateNeutral;
import com.jujin.harness.analyst.debate.DebateRisk;
import com.jujin.harness.analyst.debate.Observer;
import com.jujin.harness.analyst.DiagnosisFreshness;
import com.jujin.harness.analyst.DiagnosisReplayService;
import com.jujin.harness.analyst.LlmClient;
import com.jujin.harness.analyst.LlmClientDefault;
import com.jujin.harness.analyst.manager.ResearchManager;
import com.jujin.harness.analyst.memory.DiagnosisMemory;
import com.jujin.harness.analyst.prompt.SearchRouter;
import com.jujin.harness.analyst.QualityGateService;
import com.jujin.harness.analyst.store.DiagnosisStoreV2;
import com.jujin.harness.app.ConfigBootstrap;
import com.jujin.harness.backtest.*;
import com.jujin.harness.strategy.BuiltinStrategyModule;
import com.jujin.harness.strategy.runtime.KlineMarketDataAccess;
import com.jujin.harness.data.db.KlineStore;
import com.jujin.harness.strategy.*;
import java.nio.file.Path;
import com.jujin.freeway.flow.FlowInterceptor;
import com.jujin.freeway.flow.TaskHandler;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import java.util.LinkedHashMap;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class AnalysisModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        // ── IoC bindings (always available, no LLM dependency) ─
        // 策略插件贡献 —— 显式委托 BuiltinStrategyModule。
        // ⚠ 不能用 @SubModule：freeway 1.5.7 下子模块的 b.contribute(...) 不排空
        // （实测 StrategyPluginRegistry 注入空表，2026-11-06 回测 Job 化时发现）。
        new com.jujin.harness.strategy.BuiltinStrategyModule().bind(b);
        b.bind(DiagnosisMemory.class).to(DiagnosisMemory.class);
        b.bind(DiagnosisStoreV2.class).to(DiagnosisStoreV2.class);
        b.bind(DiagnosisFreshness.class).to(DiagnosisFreshness.class);
        b.bind(BatchDiagnosisService.class).to(BatchDiagnosisService.class);
        b.bind(BatchScoreEngine.class).to(BatchScoreEngine.class);
        b.bind(FactorEngine.class).to(FactorEngine.class);
        b.bind(BatchFactorPipeline.class).to(BatchFactorPipeline.class);
        b.bind(RecommendationService.class).to(RecommendationService.class);
        b.bind(SectorHeatService.class).to(SectorHeatService.class);
        b.bind(BacktestEngine.class).to(BacktestEngine.class);
        b.bind(StrategyPluginRegistry.class).to(StrategyPluginRegistry.class);
        b.bind(BacktestSerializer.class).to(BacktestSerializer.class);
        b.bind(BacktestJobService.class).to(BacktestJobService.class);
        b.bind(WeightCalibrationService.class).to(WeightCalibrationService.class);
        b.bind(KlineMarketDataAccess.class).to(KlineMarketDataAccess.class);
        b.bind(PortfolioService.class).to(PortfolioService.class);

        // ═══════════════════════════════════════════════════════
        // Routes — always available (no LLM dependency)
        // ═══════════════════════════════════════════════════════

        var routes = b.contribute(Route.class);

        // Search
        routes.add(Route.get("/api/search", AnalysisMetaHandlers.Search.class));
        // 诊断历史全文搜索（FTS5 派生索引，CJK LIKE 兜底）
        routes.add(Route.get("/api/diagnosis/search", AnalysisMetaHandlers.DiagnosisSearch.class));

        // Memory API (list, get, delete — reflect needs AnalyseGraph)
        routes.add(Route.get("/api/memory", AnalysisMemoryHandlers.MemoryList.class));
        routes.add(Route.get("/api/memory/{code}", AnalysisMemoryHandlers.MemoryGet.class));
        routes.add(Route.delete("/api/memory/{code}", AnalysisMemoryHandlers.MemoryDelete.class));

        // History (V2 — not LLM-dependent)
        routes.add(Route.get("/api/analysis/{code}/history", AnalysisCnDiagnosisHandlers.GetDiagnosisHistory.class));
        routes.add(Route.get("/api/analysis/history", AnalysisHistoryHandlers.HistoryRange.class));

        // System (stats, latest, full health)
        routes.add(Route.get("/api/analysis/stats", AnalysisSystemHandlers.Stats.class));
        routes.add(Route.get("/api/analysis/latest", AnalysisSystemHandlers.Latest.class));
        routes.add(Route.get("/api/health/all", AnalysisSystemHandlers.FullHealth.class));

        // Sentiment / Pulse / Watchlist overview
        routes.add(Route.get("/api/accounts", AnalysisAccountHandlers.ListAccounts.class));
        routes.add(Route.post("/api/accounts", AnalysisAccountHandlers.CreateAccount.class));
        routes.add(Route.get("/api/accounts/{id}", AnalysisAccountHandlers.GetAccount.class));
        routes.add(Route.put("/api/accounts/{id}", AnalysisAccountHandlers.UpdateAccount.class));
        routes.add(Route.delete("/api/accounts/{id}", AnalysisAccountHandlers.DeleteAccount.class));
        routes.add(Route.get("/api/accounts/{id}/watchlist", AnalysisAccountHandlers.AccountWatchlist.class));
        routes.add(Route.post("/api/accounts/{id}/watchlist", AnalysisAccountHandlers.AccountWatchlistAdd.class));
        routes.add(Route.delete("/api/accounts/{id}/watchlist", AnalysisAccountHandlers.AccountWatchlistRemove.class));
        routes.add(Route.get("/api/sentiment/{market}", AnalysisOpsHandlers.Sentiment.class));
        routes.add(Route.get("/api/pulse/{code}", AnalysisOpsHandlers.Pulse.class));
        routes.add(Route.get("/api/watchlist/overview/{market}", AnalysisOpsHandlers.WatchlistOverview.class));

        // Portfolio (read-only state)
        routes.add(Route.get("/api/portfolio", AnalysisOpsHandlers.PortfolioStateRoute.class));

        // Tool surface (web + MCP) — 观测 agent 实际可见的工具
        routes.add(Route.get("/api/tools", AnalysisToolHandlers.ListTools.class));
        routes.add(Route.get("/api/tools/mcp/status", AnalysisToolHandlers.McpStatus.class));
        routes.add(Route.post("/api/tools/mcp/reload", AnalysisToolHandlers.McpReload.class));
        // AI 自举配置 — 运行时增删 MCP server（持久化 mcp.json + 热重载）
        routes.add(Route.post("/api/tools/mcp/servers", AnalysisToolHandlers.McpAddServer.class));
        routes.add(Route.delete("/api/tools/mcp/servers/{name}", AnalysisToolHandlers.McpRemoveServer.class));

        // Batch scoring (no LLM required)
        routes.add(Route.post("/api/batch/run", AnalysisBatchHandlers.BatchRun.class));
        routes.add(Route.get("/api/batch/status", AnalysisBatchHandlers.BatchStatus.class));
        routes.add(Route.get("/api/batch/scores", AnalysisBatchHandlers.BatchScores.class));
        routes.add(Route.delete("/api/batch", AnalysisBatchHandlers.BatchStop.class));
        routes.add(Route.get("/api/batch/recommendations", AnalysisBatchHandlers.BatchRecommendations.class));
        routes.add(Route.post("/api/backtest/run", AnalysisBatchHandlers.BacktestRun.class));
        routes.add(Route.get("/api/backtest/latest", AnalysisBatchHandlers.BacktestLatest.class));
        // 回测 Job — 提交/状态/取消（Harness 实验执行器的 agent 面）
        routes.add(Route.post("/api/backtest/jobs", AnalysisBatchHandlers.BacktestJobSubmit.class));
        routes.add(Route.get("/api/backtest/jobs", AnalysisBatchHandlers.BacktestJobList.class));
        routes.add(Route.get("/api/backtest/jobs/{id}", AnalysisBatchHandlers.BacktestJobStatus.class));
        routes.add(Route.delete("/api/backtest/jobs/{id}", AnalysisBatchHandlers.BacktestJobCancel.class));
        // 判断验证账本（路线 B 阶段 3：诊断结论的失效条件账本）
        routes.add(Route.get("/api/invalidations", AnalysisToolHandlers.Invalidations.class));
        // 权重网格标定（旧 fa cal 的服务端重建）
        routes.add(Route.post("/api/backtest/calibrate", AnalysisBatchHandlers.BacktestCalibrate.class));
        routes.add(Route.get("/api/backtest/calibrate", AnalysisBatchHandlers.BacktestCalibrateList.class));
        routes.add(Route.get("/api/backtest/calibrate/{id}", AnalysisBatchHandlers.BacktestCalibrateReport.class));
        // data-pack 导出/导入（公共数据打包与还原——新装零等待）
        routes.add(Route.post("/api/admin/export-datapack", AnalysisBatchHandlers.DataPackExport.class));
        routes.add(Route.post("/api/admin/import-datapack", AnalysisBatchHandlers.DataPackImport.class));

        // EventBus 订阅：回测事件 → BacktestLogger
        b.contribute(RuntimeHook.class).add(
            new RuntimeHook() {
                @Override public void start(Container c) {
                    c.get(EventBus.class).subscribe(BacktestEvent.DailyClosed.class, event -> {
                        BacktestLogger.daily(event.date(), event.record().nav(),
                            event.benchmarkNav(), event.record().positions().size(),
                            event.record().cash());
                    });
                }
            });

        // LLM-dependent endpoints are always bound — each handler answers 503
        // per-request via LlmReadiness (full AppConfig cascade, incl. CLI/profile
        // tiers invisible to bind-time checks). No bind-time gate by design.

        // ═══════════════════════════════════════════════════════
        // LLM-dependent IoC bindings
        // ═══════════════════════════════════════════════════════

        // Diagnosis pipeline sub-components (field-injected into AnalyseGraph)
        b.bind(AnalystMarket.class).to(AnalystMarket.class);
        b.bind(AnalystFundamentals.class).to(AnalystFundamentals.class);
        b.bind(AnalystSentiment.class).to(AnalystSentiment.class);
        b.bind(AnalystNews.class).to(AnalystNews.class);
        b.bind(AnalystPolicy.class).to(AnalystPolicy.class);
        b.bind(AnalystLockup.class).to(AnalystLockup.class);
        b.bind(AnalystHotMoney.class).to(AnalystHotMoney.class);
        b.bind(ResearchManager.class).to(ResearchManager.class);
        // 诊断历史 FTS 派生索引（文件为真源，可重建）
        b.bind(com.jujin.harness.analyst.store.DiagnosisSearchIndex.class)
            .to(c -> new com.jujin.harness.analyst.store.DiagnosisSearchIndex(
                c.get(com.jujin.harness.data.db.UserDatabases.class),
                c.get(Path.class, "appDir")));
        // 诊断闭环（路线 B 阶段 3）：失效条件→验证单 + 价格型自动预警
        b.bind(com.jujin.harness.analyst.DiagnosisCloser.class).to(c ->
            new com.jujin.harness.analyst.DiagnosisCloser(
                c.get(com.jujin.harness.data.db.InvalidationTracker.class),
                c.get(com.jujin.harness.data.service.AlertService.class)));
        // 诊断历史能力（驻 analyst——依赖 DiagnosisStoreV2，data 不依赖 analyst）
        b.contribute(com.jujin.harness.data.ability.Ability.class)
            .add(com.jujin.harness.analyst.store.DiagnosisHistoryAbility.class);
        b.contribute(com.jujin.harness.data.ability.Ability.class)
            .add(com.jujin.harness.analysis.BacktestAbility.class);
        b.contribute(com.jujin.harness.data.ability.Ability.class)
            .add(com.jujin.harness.analysis.InvalidationAbility.class);
        b.bind(com.jujin.harness.analysis.DataPackService.class).to(com.jujin.harness.analysis.DataPackService.class);
        // 分析型能力（阶段 1）——7 个角色分析师接入能力池；编排能力（阶段 2）——ask_analyst 门面
        var analysisAbilities = b.contribute(com.jujin.harness.data.ability.AnalysisAbility.class);
        analysisAbilities.add("analyst-market",
            c -> new com.jujin.harness.analyst.analyst.AnalystAnalysisAdapter(
                c.get(AnalystMarket.class), c.get(com.jujin.harness.analyst.LlmClient.class, "fast")));
        analysisAbilities.add("analyst-fundamentals",
            c -> new com.jujin.harness.analyst.analyst.AnalystAnalysisAdapter(
                c.get(AnalystFundamentals.class), c.get(com.jujin.harness.analyst.LlmClient.class, "fast")));
        analysisAbilities.add("analyst-sentiment",
            c -> new com.jujin.harness.analyst.analyst.AnalystAnalysisAdapter(
                c.get(AnalystSentiment.class), c.get(com.jujin.harness.analyst.LlmClient.class, "fast")));
        analysisAbilities.add("analyst-news",
            c -> new com.jujin.harness.analyst.analyst.AnalystAnalysisAdapter(
                c.get(AnalystNews.class), c.get(com.jujin.harness.analyst.LlmClient.class, "fast")));
        analysisAbilities.add("analyst-policy",
            c -> new com.jujin.harness.analyst.analyst.AnalystAnalysisAdapter(
                c.get(AnalystPolicy.class), c.get(com.jujin.harness.analyst.LlmClient.class, "fast")));
        analysisAbilities.add("analyst-lockup",
            c -> new com.jujin.harness.analyst.analyst.AnalystAnalysisAdapter(
                c.get(AnalystLockup.class), c.get(com.jujin.harness.analyst.LlmClient.class, "fast")));
        analysisAbilities.add("analyst-hot_money",
            c -> new com.jujin.harness.analyst.analyst.AnalystAnalysisAdapter(
                c.get(AnalystHotMoney.class), c.get(com.jujin.harness.analyst.LlmClient.class, "fast")));
        b.contribute(com.jujin.harness.data.ability.Ability.class)
            .add(com.jujin.harness.analyst.ability.ResearchOrchestrationAbility.class);
        b.bind(DebateBullBear.class).to(DebateBullBear.class);
        b.bind(DebateRisk.class).to(DebateRisk.class);
        b.bind(DebateNeutral.class).to(DebateNeutral.class);
        b.bind(Observer.class).to(Observer.class);
        b.bind(AssumptionExtractor.class).to(AssumptionExtractor.class);
        b.bind(CatalystHunter.class).to(CatalystHunter.class);
        b.bind(QualityGateService.class).to(QualityGateService.class);
        b.bind(CompletenessGate.class).to(CompletenessGate.class);

        b.bind(AnalyseGraph.class).to(AnalyseGraph.class);

        // ── Flow plane: interceptor + named task handlers (@name resolution) ──
        // The diagnosis graph references handlers by id ("@core:collect" etc.);
        // the engine resolves them via container.get(TaskHandler.class, id),
        // so every graph task id is bound here. Provider lambdas resolve
        // collaborators at realization, keeping declaration order irrelevant.
        // Handler bodies stay in AnalyseGraph / their owner services — this
        // block only names them.
        b.contribute(FlowInterceptor.class).add(DiagnosisInterceptor.class);
        task(b, "core:collect", c -> (ctx, node) -> c.get(AnalyseGraph.class).collectData(ctx, node));
        task(b, "core:quality_gate", c -> (ctx, node) -> c.get(AnalyseGraph.class).qualityGate(ctx, node));
        task(b, "core:assumptions", c -> (ctx, node) -> c.get(AssumptionExtractor.class).extract(ctx));
        task(b, "core:manager", c -> (ctx, node) -> c.get(ResearchManager.class).synthesize(ctx));
        task(b, "core:catalyst", c -> (ctx, node) -> c.get(CatalystHunter.class).hunt(ctx));
        task(b, "core:plan", c -> (ctx, node) -> c.get(AnalyseGraph.class).makePlan(ctx, node));
        task(b, "core:trader", c -> (ctx, node) -> c.get(AnalyseGraph.class).trade(ctx, node));
        task(b, "core:completeness", c -> (ctx, node) -> c.get(CompletenessGate.class).check(ctx));
        task(b, "core:pm", c -> (ctx, node) -> c.get(AnalyseGraph.class).finalDecide(ctx, node));
        task(b, "core:neutral_debate",
            c -> (ctx, node) -> c.get(DebateNeutral.class).evaluate(ctx, PipelineContract.debateRoundsOf(ctx)));
        // Pass the ACTUAL rounds for this run: in light mode no debate has happened,
        // so the observer must not be told to review one.
        task(b, "core:observer",
            c -> (ctx, node) -> c.get(Observer.class).observe(ctx,
                "light".equals(ctx.getAs(KEY.MODE)) ? 0 : PipelineContract.debateRoundsOf(ctx)));
        task(b, "analyst:market", c -> (ctx, node) -> c.get(AnalystMarket.class).analyze(ctx));
        task(b, "analyst:fundamentals", c -> (ctx, node) -> c.get(AnalystFundamentals.class).analyze(ctx));
        task(b, "analyst:sentiment", c -> (ctx, node) -> c.get(AnalystSentiment.class).analyze(ctx));
        task(b, "analyst:news", c -> (ctx, node) -> c.get(AnalystNews.class).analyze(ctx));
        task(b, "analyst:policy", c -> (ctx, node) -> c.get(AnalystPolicy.class).analyze(ctx));
        task(b, "analyst:lockup", c -> (ctx, node) -> c.get(AnalystLockup.class).analyze(ctx));
        task(b, "analyst:hot_money", c -> (ctx, node) -> c.get(AnalystHotMoney.class).analyze(ctx));
        for (int r = 0; r < PipelineContract.DEBATE_ROUNDS_MAX; r++) {
            final int round = r;
            task(b, "debate:bull_" + round,
                c -> (ctx, node) -> c.get(DebateBullBear.class).runDebateRound("bull", round, ctx));
            task(b, "debate:bear_" + round,
                c -> (ctx, node) -> c.get(DebateBullBear.class).runDebateRound("bear", round, ctx));
        }
        // One call per round produces all three stances (was 3 calls per round).
        for (int r = 0; r < PipelineContract.RISK_ROUNDS; r++) {
            final int round = r;
            task(b, "risk:round_" + round,
                c -> (ctx, node) -> c.get(DebateRisk.class).runAllStances(round, ctx));
        }
        b.bind(SearchRouter.class).to(SearchRouter.class);
        b.bind(DiagnosisReplayService.class).to(DiagnosisReplayService.class);
        // LLM availability gate (runtime @Value — always bound, handlers answer 503)
        b.bind(LlmReadiness.class).to(LlmReadiness.class);
        // LLM client bindings (fast / deep / thinking)
        b.bind(LlmClient.class).id("fast").to(LlmClientDefault.FastLlmClient.class).primary();
        b.bind(LlmClient.class).id("deep").to(LlmClientDefault.DeepLlmClient.class);
        b.bind(LlmClient.class).id("thinking").to(LlmClientDefault.ThinkingLlmClient.class);

        // ═══════════════════════════════════════════════════════
        // LLM-dependent routes
        // ═══════════════════════════════════════════════════════

        var r = b.contribute(Route.class);

        // DAG (needs AnalyseGraph — registered here when LLM is ready)
        r.add(Route.get("/api/dag", AnalysisSystemHandlers.Dag.class));

        // Health
        r.add(Route.get("/api/analysis/health", AnalysisMetaHandlers.Health.class));

        // Diagnosis — CN
        r.add(Route.get("/api/analysis/{code}", AnalysisCnDiagnosisHandlers.Diagnose.class));
        r.add(Route.get("/api/analysis/{code}/stream", AnalysisCnDiagnosisHandlers.DiagnoseStream.class));
        r.add(Route.get("/api/analysis/{code}/latest", AnalysisCnDiagnosisHandlers.GetLatestDiagnosis.class));
        r.add(Route.post("/api/analysis/batch/status", AnalysisCnDiagnosisHandlers.BatchDiagnosisStatus.class));
        r.add(Route.get("/api/analysis/{code}/trend", AnalysisCnTrendHandlers.Trend.class));
        r.add(Route.get("/api/analysis/{code}/report", AnalysisReportHandlers.Report.class));
        r.add(Route.post("/api/analysis/{code}/rerun", AnalysisDiagnosisHandlers.ReRun.class));

        // Batch / Compare
        r.add(Route.get("/api/analysis/batch/{market}", AnalysisDiagnosisHandlers.BatchDiagnose.class));
        r.add(Route.get("/api/compare", AnalysisCompareHandlers.Compare.class));

        // Backtest
        r.add(Route.get("/api/backtest/{code}", AnalysisBacktestHandlers.Backtest.class));
        r.add(Route.get("/api/backtest/batch/{market}", AnalysisBacktestHandlers.BatchBacktest.class));
        r.add(Route.get("/api/backtest/batch/{market}/csv", AnalysisBacktestHandlers.BatchBacktestCsv.class));

        // Portfolio execute (trade execution needs AnalyseGraph)
        r.add(Route.post("/api/portfolio/execute", AnalysisOpsHandlers.PortfolioExecute.class));

        // Memory reflect (needs AnalyseGraph)
        r.add(Route.post("/api/memory/{code}/reflect", AnalysisMemoryHandlers.MemoryReflect.class));

        // DataFeed info
        r.add(Route.get("/api/datafeed", AnalysisSystemHandlers.DataFeedInfo.class));

        // ── LLM health check (aggregated at /healthz) ────────
        // Evaluated per check, not bind-time: sees sysprop/env/config.json live
        // (CLI-arg keys are visible to handlers via LlmReadiness, not here).
        b.contribute(com.jujin.freeway.http.filter.HealthCheck.class).add("llm", () -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("ready", ConfigBootstrap.resolveApiKey() != null);
            m.put("markets", "CN,US,HK");
            return m;
        });

    }

    /** Binds one named graph task; ids mirror the task names in graphs/stock-diagnosis.json. */
    private static void task(Binder b, String id, Function<Container, TaskHandler> factory) {
        b.bind(TaskHandler.class).to(factory).id(id);
    }
}
