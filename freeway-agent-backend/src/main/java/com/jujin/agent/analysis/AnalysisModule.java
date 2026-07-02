package com.jujin.agent.analysis;

import com.jujin.agent.analysis.handler.*;
import com.jujin.agent.chat.ChatAgent;
import com.jujin.agent.chat.ChatMemory;
import com.jujin.agent.chat.handler.ChatHandler;
import com.jujin.agent.data.*;
import com.jujin.agent.data.db.KlineStore;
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

    private static long minutesUntil(int h, int m) {
        var now = LocalTime.now();
        long mins = (h * 60L + m) - (now.getHour() * 60L + now.getMinute());
        return mins <= 0 ? mins + 24 * 60 : mins;
    }

    @Override
    public void bind(Binder b) {
        boolean ready = ConfigStore.resolveApiKey() != null;

        // ── Metrics (always available, no dependencies) ──────
        var routes = b.contribute(Route.class);
        routes.add(Route.get("/api/metrics", ctx -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("markets", "CN,US,HK");
            m.put("llm", ready ? "configured" : "disabled");
            ctx.sendJson(200, m);
        }));

        if (!ready) {
            var help = Map.of("error", "LLM not configured",
                "help", "Set env: LLM_API_KEY, LLM_BASE_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL");
            for (var p : List.of("/api/analysis/{code}", "/api/us/analysis/{ticker}",
                    "/api/hk/analysis/{code}", "/api/analysis/{code}/stream",
                    "/api/us/analysis/{ticker}/stream", "/api/hk/analysis/{code}/stream"))
                routes.add(Route.get(p, ctx -> ctx.sendJson(503, help)));
            return;
        }

        // ── IoC bindings ─────────────────────────────────────
        b.bind(NewsClient.class).to(NewsClient.class);
        b.bind(FundFlowClient.class).to(FundFlowClient.class);
        b.bind(FundamentalsClient.class).to(FundamentalsClient.class);
        b.bind(DiagnosisMemory.class).to(DiagnosisMemory.class);
        b.bind(PortfolioService.class).to(PortfolioService.class);
        b.bind(DiagnosisStore.class).to(DiagnosisStore.class);
        b.bind(AnalyseGraph.class).to(AnalyseGraph.class);
        b.bind(SearchRouter.class).to(c -> new SearchRouter(
            c.get(NewsClient.class), new XueqiuClient()));
        b.bind(ChatMemory.class).to(ChatMemory.class);
        b.bind(ChatAgent.class).to(c -> new ChatAgent(
            c.get(LlmClient.class, "deep"), c.get(AnalyseGraph.class),
            new BacktestService(c.get(AnalyseGraph.class), c.get(KlineStore.class),
                c.get(FundamentalsClient.class), c.get(NewsClient.class)),
            c.get(StockNameIndex.class), c.get(WatchlistStore.class),
            c.get(PortfolioService.class), c.get(SearchRouter.class),
            c.get(ChatMemory.class)));
        var apiKey = ConfigStore.resolveApiKey();
        b.bind(LlmClient.class).id("fast").to(c -> new FastLlmClient(apiKey)).primary();
        b.bind(LlmClient.class).id("deep").to(c -> new DeepLlmClient(apiKey));

        // ═══════════════════════════════════════════════════════
        // Routes — Class-based (container injects dependencies)
        // ═══════════════════════════════════════════════════════

        var r = b.contribute(Route.class);

        // Chat (conversational agent)
        r.add(Route.get("/api/chat", ChatHandler.ChatStream.class));

        // Health
        r.add(Route.get("/api/analysis/health", AnalysisMetaHandlers.Health.class));

        // Search
        r.add(Route.get("/api/search", AnalysisMetaHandlers.Search.class));

        // Diagnosis — CN
        r.add(Route.get("/api/analysis/{code}", AnalysisCnDiagnosisHandlers.Diagnose.class));
        r.add(Route.get("/api/analysis/{code}/stream", AnalysisCnDiagnosisHandlers.DiagnoseStream.class));
        r.add(Route.get("/api/analysis/{code}/trend", AnalysisCnTrendHandlers.Trend.class));
        r.add(Route.get("/api/analysis/{code}/report", AnalysisReportHandlers.Report.class));
        r.add(Route.post("/api/analysis/{code}/rerun", AnalysisDiagnosisHandlers.ReRun.class));

        // Diagnosis — US
        r.add(Route.get("/api/us/analysis/{ticker}", AnalysisMarketHandlers.UsDiagnose.class));
        r.add(Route.get("/api/us/analysis/{ticker}/stream", AnalysisMarketHandlers.UsDiagnoseStream.class));

        // Diagnosis — HK
        r.add(Route.get("/api/hk/analysis/{code}", AnalysisMarketHandlers.HkDiagnose.class));
        r.add(Route.get("/api/hk/analysis/{code}/stream", AnalysisMarketHandlers.HkDiagnoseStream.class));

        // History
        r.add(Route.get("/api/analysis/{code}/history", AnalysisHistoryHandlers.History.class));
        r.add(Route.get("/api/analysis/history", AnalysisHistoryHandlers.HistoryRange.class));

        // Batch / Compare
        r.add(Route.get("/api/analysis/batch/{market}", AnalysisDiagnosisHandlers.BatchDiagnose.class));
        r.add(Route.get("/api/compare", AnalysisCompareHandlers.Compare.class));

        // Backtest
        r.add(Route.get("/api/backtest/{code}", AnalysisBacktestHandlers.Backtest.class));
        r.add(Route.get("/api/backtest/batch/{market}", AnalysisBacktestHandlers.BatchBacktest.class));
        r.add(Route.get("/api/backtest/batch/{market}/csv", AnalysisBacktestHandlers.BatchBacktestCsv.class));

        // Portfolio
        r.add(Route.get("/api/portfolio", AnalysisOpsHandlers.PortfolioStateRoute.class));
        r.add(Route.post("/api/portfolio/execute", AnalysisOpsHandlers.PortfolioExecute.class));

        // Sentiment / Pulse
        r.add(Route.get("/api/sentiment/{market}", AnalysisOpsHandlers.Sentiment.class));
        r.add(Route.get("/api/pulse/{code}", AnalysisOpsHandlers.Pulse.class));

        // Watchlist overview
        r.add(Route.get("/api/watchlist/overview/{market}", AnalysisOpsHandlers.WatchlistOverview.class));

        // Stats / Latest
        r.add(Route.get("/api/analysis/stats", AnalysisSystemHandlers.Stats.class));
        r.add(Route.get("/api/analysis/latest", AnalysisSystemHandlers.Latest.class));

        // DAG / DataFeed / Health
        r.add(Route.get("/api/dag", AnalysisSystemHandlers.Dag.class));
        r.add(Route.get("/api/datafeed", AnalysisSystemHandlers.DataFeedInfo.class));
        r.add(Route.get("/api/health/all", AnalysisSystemHandlers.FullHealth.class));

        // Memory API
        r.add(Route.get("/api/memory", AnalysisMemoryHandlers.MemoryList.class));
        r.add(Route.get("/api/memory/{code}", AnalysisMemoryHandlers.MemoryGet.class));
        r.add(Route.post("/api/memory/{code}/reflect", AnalysisMemoryHandlers.MemoryReflect.class));
        r.add(Route.delete("/api/memory/{code}", AnalysisMemoryHandlers.MemoryDelete.class));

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
        });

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
        });
    }
}
