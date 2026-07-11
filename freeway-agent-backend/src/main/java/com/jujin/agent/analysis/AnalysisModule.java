package com.jujin.agent.analysis;

import com.jujin.agent.analysis.analyst.*;
import com.jujin.agent.analysis.debate.*;
import com.jujin.agent.analysis.handler.*;
import com.jujin.agent.analysis.manager.*;
// TODO: Re-enable after chat module refactoring
// import com.jujin.agent.chat.ChatAgent;
// import com.jujin.agent.chat.ChatMemory;
// import com.jujin.agent.chat.handler.ChatHandler;
import com.jujin.agent.data.*;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.store.LocalDataStore;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalTime;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class AnalysisModule implements ModuleEx {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisModule.class);

    private static long minutesUntil(int h, int m) { return TimeUtils.minutesUntil(h, m); }

    @Override
    public void bind(Binder b) {
        // Check API key via ConfigStore cascade (sysprop → env → config.json, with DEEPSEEK fallback)
        boolean ready = ConfigStore.resolveApiKey() != null;

        // ── IoC bindings (always available, no LLM dependency) ─
        b.bind(DiagnosisMemory.class).to(DiagnosisMemory.class);
        b.bind(DiagnosisStoreV2.class).to(DiagnosisStoreV2.class);
        b.bind(DiagnosisFreshness.class).to(DiagnosisFreshness.class);
        b.bind(BatchDiagnosisService.class).to(BatchDiagnosisService.class);
        b.bind(BatchScoreEngine.class).to(BatchScoreEngine.class);
        b.bind(RecommendationService.class).to(RecommendationService.class);
        b.bind(KellyCalibrationService.class).to(KellyCalibrationService.class);
        b.bind(SectorHeatService.class).to(SectorHeatService.class);
        b.bind(BacktestEngine.class).to(BacktestEngine.create());
        b.bind(BacktestSerializer.class).to(
            new BacktestSerializer(Path.of(System.getProperty("user.home"), ".freeway-agent")));
        b.bind(com.jujin.agent.analysis.KlineMarketDataAccess.class).to(
            com.jujin.agent.analysis.KlineMarketDataAccess.class);
        b.bind(PortfolioService.class).to(PortfolioService.class);
        b.bind(LocalDataStore.class).to(LocalDataStore.class);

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
        routes.add(Route.post("/api/batch/calibrate", AnalysisBatchHandlers.BatchCalibrate.class));
        routes.add(Route.get("/api/batch/weights", AnalysisBatchHandlers.WeightsStatus.class));
        routes.add(Route.post("/api/batch/weights/reset", AnalysisBatchHandlers.WeightsReset.class));
        routes.add(Route.post("/api/backtest/run", AnalysisBatchHandlers.BacktestRun.class));
        routes.add(Route.get("/api/backtest/latest", AnalysisBatchHandlers.BacktestLatest.class));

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
        b.bind(MarketAnalyst.class).to(MarketAnalyst.class);
        b.bind(FundamentalsAnalyst.class).to(FundamentalsAnalyst.class);
        b.bind(SentimentAnalyst.class).to(SentimentAnalyst.class);
        b.bind(NewsAnalyst.class).to(NewsAnalyst.class);
        b.bind(PolicyAnalyst.class).to(PolicyAnalyst.class);
        b.bind(LockupAnalyst.class).to(LockupAnalyst.class);
        b.bind(HotMoneyAnalyst.class).to(HotMoneyAnalyst.class);
        b.bind(ResearchManager.class).to(ResearchManager.class);
        b.bind(BullBearDebate.class).to(BullBearDebate.class);
        b.bind(RiskDebate.class).to(RiskDebate.class);
        b.bind(NeutralDebate.class).to(NeutralDebate.class);
        b.bind(Observer.class).to(Observer.class);
        b.bind(AssumptionExtractor.class).to(AssumptionExtractor.class);
        b.bind(CatalystHunter.class).to(CatalystHunter.class);
        b.bind(QualityGateService.class).to(QualityGateService.class);
        b.bind(CompletenessGate.class).to(CompletenessGate.class);

        b.bind(AnalyseGraph.class).to(AnalyseGraph.class);
        b.bind(SearchRouter.class).to(SearchRouter.class);
        // TODO: Re-enable ChatMemory after chat module refactoring
        // b.bind(ChatMemory.class).to(ChatMemory.class);
        b.bind(BacktestService.class).to(BacktestService.class);
        b.bind(LlmClient.class).id("fast").to(FastLlmClient.class).primary();
        b.bind(LlmClient.class).id("deep").to(DeepLlmClient.class);
        b.bind(LlmClient.class).id("thinking").to(ThinkingLlmClient.class);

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

        // ═══════════════════════════════════════════════════════
        // Runtime Hooks
        // ═══════════════════════════════════════════════════════

        // Auto-diagnosis (with persistence for regression comparison)
        b.contribute(RuntimeHook.class).add("auto.diag", new RuntimeHook() {
            private ScheduledExecutorService exec;

            @Override
            public void start(Container c) {
                exec = Executors.newSingleThreadScheduledExecutor();
                exec.scheduleAtFixedRate(() -> {
                    try {
                        var g = c.get(AnalyseGraph.class);
                        var store = c.get(DiagnosisStoreV2.class);
                        var stocks = c.get(WatchlistStore.class).load(Market.CN);
                        for (String code : stocks) {
                            try {
                                var result = g.diagnoseLight(code, Market.CN);
                                store.save(result, Market.CN, "value");
                            } catch (Exception ignored) {
                            }
                        }
                    } catch (Exception e) {
                        LOG.warn("[auto-diag] {}", e.getMessage());
                    }
                }, minutesUntil(17, 0), 24 * 60, TimeUnit.MINUTES);
            }

            @Override
            public void stop(Container c) {
                if (exec != null) exec.shutdownNow();
            }
        }).after("data.scheduler");

        // Auto-reflect — resolve all pending memory entries daily at 06:00
        b.contribute(RuntimeHook.class).add("auto.reflect", new RuntimeHook() {
            private ScheduledExecutorService exec;

            @Override
            public void start(Container c) {
                exec = Executors.newSingleThreadScheduledExecutor();
                exec.scheduleAtFixedRate(() -> {
                    try {
                        c.get(AnalyseGraph.class).resolveAllPending();
                    } catch (Exception e) {
                        LOG.warn("[auto-reflect] {}", e.getMessage());
                    }
                }, minutesUntil(6, 0), 24 * 60, TimeUnit.MINUTES);
            }

            @Override
            public void stop(Container c) {
                if (exec != null) exec.shutdownNow();
            }
        }).after("data.scheduler");
    }
}
