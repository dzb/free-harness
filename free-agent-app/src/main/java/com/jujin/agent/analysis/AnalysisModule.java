package com.jujin.agent.analysis;

import com.jujin.agent.analyst.analyst.*;
import com.jujin.agent.analyst.debate.*;
import com.jujin.agent.analyst.manager.ResearchManager;
import com.jujin.agent.analysis.handler.*;
import com.jujin.agent.analysis.BatchDiagnosisService;
import com.jujin.agent.strategy.*;
import com.jujin.agent.backtest.*;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.app.ConfigBootstrap;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.EventBus;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.agent.backtest.BacktestEvent;
import com.jujin.agent.backtest.BacktestLogger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.jujin.agent.analyst.dag.CompletenessGate;
import com.jujin.agent.analyst.memory.DiagnosisMemory;
import com.jujin.agent.analyst.prompt.SearchRouter;
import com.jujin.agent.analyst.store.DiagnosisStoreV2;
import com.jujin.agent.analyst.AnalyseGraph;
import com.jujin.agent.analyst.DiagnosisFreshness;
import com.jujin.agent.analyst.DiagnosisReplayService;
import com.jujin.agent.analyst.LlmClient;
import com.jujin.agent.analyst.LlmClientDefault;
import com.jujin.agent.analyst.QualityGateService;
import com.jujin.agent.analyst.analyst.AnalystFundamentals;
import com.jujin.agent.analyst.analyst.AnalystHotMoney;
import com.jujin.agent.analyst.analyst.AnalystLockup;
import com.jujin.agent.analyst.analyst.AnalystMarket;
import com.jujin.agent.analyst.analyst.AnalystNews;
import com.jujin.agent.analyst.analyst.AnalystPolicy;
import com.jujin.agent.analyst.analyst.AnalystSentiment;
import com.jujin.agent.analyst.analyst.AssumptionExtractor;
import com.jujin.agent.analyst.analyst.CatalystHunter;
import com.jujin.agent.analyst.debate.DebateBullBear;
import com.jujin.agent.analyst.debate.DebateNeutral;
import com.jujin.agent.analyst.debate.DebateRisk;
import com.jujin.agent.analyst.debate.Observer;

public final class AnalysisModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        // Check API key via app config provider (sysprop → env → config.json, with DEEPSEEK fallback)
        boolean ready = ConfigBootstrap.resolveApiKey() != null;

        // ── IoC bindings (always available, no LLM dependency) ─
        b.bind(DiagnosisMemory.class).to(DiagnosisMemory.class);
        b.bind(DiagnosisStoreV2.class).to(DiagnosisStoreV2.class);
        b.bind(DiagnosisFreshness.class).to(DiagnosisFreshness.class);
        b.bind(BatchDiagnosisService.class).to(BatchDiagnosisService.class);
        b.bind(BatchScoreEngine.class).to(BatchScoreEngine.class);
        b.bind(FactorEngine.class).to(FactorEngine.class);
        b.bind(BatchFactorPipeline.class).to(BatchFactorPipeline.class);
        b.bind(WeightCalibrator.class).to(WeightCalibrator.class);
        b.bind(RecommendationService.class).to(RecommendationService.class);
        b.bind(SectorHeatService.class).to(SectorHeatService.class);
        b.bind(BacktestEngine.class).to(BacktestEngine.class);
        b.bind(BacktestSerializer.class).to(BacktestSerializer.class);
        b.bind(com.jujin.agent.backtest.KlineMarketDataAccess.class).to(
            com.jujin.agent.backtest.KlineMarketDataAccess.class);
        b.bind(PortfolioService.class).to(PortfolioService.class);

        // ═══════════════════════════════════════════════════════
        // Routes — always available (no LLM dependency)
        // ═══════════════════════════════════════════════════════

        var routes = b.contribute(Route.class);

        // Search
        routes.add(Route.get("/api/search", AnalysisMetaHandlers.Search.class));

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
        routes.add(Route.get("/api/sentiment/{market}", AnalysisOpsHandlers.Sentiment.class));
        routes.add(Route.get("/api/pulse/{code}", AnalysisOpsHandlers.Pulse.class));
        routes.add(Route.get("/api/watchlist/overview/{market}", AnalysisOpsHandlers.WatchlistOverview.class));

        // Portfolio (read-only state)
        routes.add(Route.get("/api/portfolio", AnalysisOpsHandlers.PortfolioStateRoute.class));

        // Batch scoring (no LLM required)
        routes.add(Route.post("/api/batch/run", AnalysisBatchHandlers.BatchRun.class));
        routes.add(Route.get("/api/batch/status", AnalysisBatchHandlers.BatchStatus.class));
        routes.add(Route.get("/api/batch/scores", AnalysisBatchHandlers.BatchScores.class));
        routes.add(Route.delete("/api/batch", AnalysisBatchHandlers.BatchStop.class));
        routes.add(Route.get("/api/batch/recommendations", AnalysisBatchHandlers.BatchRecommendations.class));
        routes.add(Route.get("/api/batch/weights", AnalysisBatchHandlers.WeightsStatus.class));
        routes.add(Route.post("/api/batch/weights/reset", AnalysisBatchHandlers.WeightsReset.class));
        routes.add(Route.post("/api/backtest/run", AnalysisBatchHandlers.BacktestRun.class));
        routes.add(Route.get("/api/backtest/latest", AnalysisBatchHandlers.BacktestLatest.class));
        routes.add(Route.post("/api/batch/calibrate", AnalysisBatchHandlers.CalibrateWeights.class));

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

        if (!ready) {
            var help = Map.of("error", "LLM not configured",
                "help", "Set env: LLM_API_KEY, LLM_BASE_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL");
            // LLM-dependent endpoints — return 503 with help message
            for (var p : List.of(
                    "/api/chat",
                    "/api/analysis/health",
                    "/api/analysis/{code}", "/api/analysis/{code}/stream",
                    "/api/analysis/{code}/trend", "/api/analysis/{code}/report",
                    "/api/us/analysis/{ticker}", "/api/us/analysis/{ticker}/stream",
                    "/api/hk/analysis/{code}", "/api/hk/analysis/{code}/stream",
                    "/api/compare", "/api/datafeed",
                    "/api/backtest/{code}", "/api/backtest/batch/{market}",
                    "/api/backtest/batch/{market}/csv"))
                routes.add(Route.get(p, ctx -> ctx.sendJson(503, help)));
            for (var p : List.of(
                    "/api/analysis/{code}/rerun",
                    "/api/analysis/batch/{market}",
                    "/api/memory/{code}/reflect",
                    "/api/portfolio/execute"))
                routes.add(Route.post(p, ctx -> ctx.sendJson(503, help)));
            // DAG needs AnalyseGraph — also return 503
            routes.add(Route.get("/api/dag", ctx -> ctx.sendJson(503, help)));
            return;
        }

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
        b.bind(DebateBullBear.class).to(DebateBullBear.class);
        b.bind(DebateRisk.class).to(DebateRisk.class);
        b.bind(DebateNeutral.class).to(DebateNeutral.class);
        b.bind(Observer.class).to(Observer.class);
        b.bind(AssumptionExtractor.class).to(AssumptionExtractor.class);
        b.bind(CatalystHunter.class).to(CatalystHunter.class);
        b.bind(QualityGateService.class).to(QualityGateService.class);
        b.bind(CompletenessGate.class).to(CompletenessGate.class);

        b.bind(AnalyseGraph.class).to(AnalyseGraph.class);
        b.bind(SearchRouter.class).to(SearchRouter.class);
        b.bind(DiagnosisReplayService.class).to(DiagnosisReplayService.class);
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

        // Diagnosis — US
        r.add(Route.get("/api/us/analysis/{ticker}", AnalysisMarketHandlers.UsDiagnose.class));
        r.add(Route.get("/api/us/analysis/{ticker}/stream", AnalysisMarketHandlers.UsDiagnoseStream.class));

        // Diagnosis — HK
        r.add(Route.get("/api/hk/analysis/{code}", AnalysisMarketHandlers.HkDiagnose.class));
        r.add(Route.get("/api/hk/analysis/{code}/stream", AnalysisMarketHandlers.HkDiagnoseStream.class));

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

        // ── LLM health check (aggregated at /health) ────────
        b.contribute(com.jujin.freeway.http.filter.HealthCheck.class).add("llm", () -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("ready", ready);
            m.put("markets", "CN,US,HK");
            return m;
        });

    }
}
