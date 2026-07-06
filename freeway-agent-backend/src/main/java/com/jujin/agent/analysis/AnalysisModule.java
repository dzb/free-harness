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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class AnalysisModule implements ModuleEx {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisModule.class);

    private static long minutesUntil(int h, int m) { return TimeUtils.minutesUntil(h, m); }

    private static String nv(com.jujin.freeway.boot.AppConfig cfg, String key, String def) {
        String v = cfg.get(key);
        return v != null && !v.isBlank() ? v : def;
    }

    private static String resolveApiKey(com.jujin.freeway.boot.AppConfig cfg) {
        String v = cfg.get("LLM_API_KEY");
        if (v != null && !v.isBlank()) return v;
        v = cfg.get("DEEPSEEK_API_KEY");
        if (v != null && !v.isBlank()) return v;
        // Direct env/sysprop fallback for unit tests
        v = System.getProperty("LLM_API_KEY");
        if (v == null) v = System.getenv("LLM_API_KEY");
        if (v == null) v = System.getProperty("DEEPSEEK_API_KEY");
        if (v == null) v = System.getenv("DEEPSEEK_API_KEY");
        return v;
    }

    @Override
    public void bind(Binder b) {
        // Check API key via Freeway cascade first, then direct env/sysprop
        boolean ready = ConfigStore.resolveApiKey() != null
            || System.getenv("FREEWAY_LLM_API_KEY") != null
            || System.getenv("LLM_API_KEY") != null;

        // ── IoC bindings (always available, no LLM dependency) ─
        b.bind(DiagnosisMemory.class).to(DiagnosisMemory.class);
        b.bind(DiagnosisStoreV2.class).to(DiagnosisStoreV2.class);
        b.bind(BatchDiagnosisService.class).to(BatchDiagnosisService.class);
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

        // System (stats, latest, dag, full health)
        routes.add(Route.get("/api/analysis/stats", AnalysisSystemHandlers.Stats.class));
        routes.add(Route.get("/api/analysis/latest", AnalysisSystemHandlers.Latest.class));
        routes.add(Route.get("/api/dag", AnalysisSystemHandlers.Dag.class));
        routes.add(Route.get("/api/health/all", AnalysisSystemHandlers.FullHealth.class));

        // Sentiment / Pulse / Watchlist overview
        routes.add(Route.get("/api/sentiment/{market}", AnalysisOpsHandlers.Sentiment.class));
        routes.add(Route.get("/api/pulse/{code}", AnalysisOpsHandlers.Pulse.class));
        routes.add(Route.get("/api/watchlist/overview/{market}", AnalysisOpsHandlers.WatchlistOverview.class));

        // Portfolio (read-only state)
        routes.add(Route.get("/api/portfolio", AnalysisOpsHandlers.PortfolioStateRoute.class));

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
        b.bind(SearchRouter.class).to(c -> new SearchRouter(
            c.get(NewsClient.class), c.get(XueqiuClient.class)));
        // TODO: Re-enable ChatMemory after chat module refactoring
        // b.bind(ChatMemory.class).to(ChatMemory.class);
        b.bind(BacktestService.class).to(BacktestService.class);
        // TODO: Re-enable ChatAgent after chat module refactoring
        // b.bind(ChatAgent.class).to(c -> new ChatAgent(
        //     c.get(LlmClient.class, "deep"), c.get(AnalyseGraph.class),
        //     c.get(BacktestService.class),
        //     c.get(StockNameIndex.class), c.get(WatchlistStore.class),
        //     c.get(PortfolioService.class), c.get(SearchRouter.class),
        //     c.get(ChatMemory.class)));
        b.bind(LlmClient.class).id("fast").to(c -> {
            var cfg = c.get(com.jujin.freeway.boot.AppConfig.class);
            String baseUrl = nv(cfg, "LLM_BASE_URL", "https://api.deepseek.com/v1");
            String model = nv(cfg, "LLM_FAST_MODEL", "deepseek-v4-flash");
            return new FastLlmClient(resolveApiKey(cfg), baseUrl, model);
        }).primary();
        b.bind(LlmClient.class).id("deep").to(c -> {
            var cfg = c.get(com.jujin.freeway.boot.AppConfig.class);
            String baseUrl = nv(cfg, "LLM_BASE_URL", "https://api.deepseek.com/v1");
            String model = nv(cfg, "LLM_DEEP_MODEL", "deepseek-v4-pro");
            return new DeepLlmClient(resolveApiKey(cfg), baseUrl, model);
        });

        // ═══════════════════════════════════════════════════════
        // LLM-dependent routes
        // ═══════════════════════════════════════════════════════

        var r = b.contribute(Route.class);

        // Chat (conversational agent)
        // TODO: Re-enable chat routes after chat module refactoring
        // r.add(Route.get("/api/chat", ChatHandler.ChatStream.class));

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
                        var store = c.get(DiagnosisStore.class);
                        var stocks = c.get(WatchlistStore.class).load(Market.CN);
                        for (String code : stocks) {
                            try {
                                var result = g.diagnoseLight(code, Market.CN);
                                store.save(result, Market.CN);
                            } catch (Exception ignored) {
                            }
                        }
                    } catch (Exception e) {
                        LOG.warn("[auto-diag] {}", e.getMessage());
                    }
                }, minutesUntil(16, 0), 24 * 60, TimeUnit.MINUTES);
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
