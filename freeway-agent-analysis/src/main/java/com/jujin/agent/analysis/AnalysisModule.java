package com.jujin.agent.analysis;

import com.jujin.agent.analysis.handler.AnalysisHandlers;
import com.jujin.agent.analysis.handler.AnalysisHandlers2;
import com.jujin.agent.data.ConfigStore;
import com.jujin.agent.data.FundFlowClient;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.NewsClient;
import com.jujin.agent.data.WatchlistStore;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.Module2;
import com.jujin.freeway.ioc.RuntimeHook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class AnalysisModule implements Module2 {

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
        b.contribute(Route.class).add(Route.get("/api/metrics", ctx -> {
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
                b.contribute(Route.class).add(Route.get(p, ctx -> ctx.sendJson(503, help)));
            return;
        }

        // ── IoC bindings ─────────────────────────────────────
        b.bind(NewsClient.class).to(NewsClient.class);
        b.bind(FundFlowClient.class).to(FundFlowClient.class);
        b.bind(DiagnosisMemory.class).to(DiagnosisMemory.class);
        b.bind(PortfolioService.class).to(PortfolioService.class);
        b.bind(DiagnosisStore.class).to(DiagnosisStore.class);
        b.bind(AnalyseGraph.class).to(AnalyseGraph.class);
        b.bind(LlmClient.class).id("fast").to(FastLlmClient.class).primary();
        b.bind(LlmClient.class).id("deep").to(DeepLlmClient.class);

        // ═══════════════════════════════════════════════════════
        // Routes — Class-based (container injects dependencies)
        // ═══════════════════════════════════════════════════════

        var r = b.contribute(Route.class);

        // Health
        r.add(Route.get("/api/analysis/health", AnalysisHandlers.Health.class));

        // Search
        r.add(Route.get("/api/search", AnalysisHandlers.Search.class));

        // Diagnosis — CN
        r.add(Route.get("/api/analysis/{code}", AnalysisHandlers.Diagnose.class));
        r.add(Route.get("/api/analysis/{code}/stream", AnalysisHandlers.DiagnoseStream.class));
        r.add(Route.get("/api/analysis/{code}/trend", AnalysisHandlers.Trend.class));
        r.add(Route.get("/api/analysis/{code}/report", AnalysisHandlers.Report.class));
        r.add(Route.post("/api/analysis/{code}/rerun", AnalysisHandlers2.ReRun.class));

        // Diagnosis — US
        r.add(Route.get("/api/us/analysis/{ticker}", AnalysisHandlers2.UsDiagnose.class));
        r.add(Route.get("/api/us/analysis/{ticker}/stream", AnalysisHandlers2.UsDiagnoseStream.class));

        // Diagnosis — HK
        r.add(Route.get("/api/hk/analysis/{code}", AnalysisHandlers2.HkDiagnose.class));
        r.add(Route.get("/api/hk/analysis/{code}/stream", AnalysisHandlers2.HkDiagnoseStream.class));

        // History
        r.add(Route.get("/api/analysis/{code}/history", AnalysisHandlers.History.class));
        r.add(Route.get("/api/analysis/history", AnalysisHandlers.HistoryRange.class));

        // Batch / Compare
        r.add(Route.get("/api/analysis/batch/{market}", AnalysisHandlers2.BatchDiagnose.class));
        r.add(Route.get("/api/compare", AnalysisHandlers2.Compare.class));

        // Backtest
        r.add(Route.get("/api/backtest/{code}", AnalysisHandlers2.Backtest.class));
        r.add(Route.get("/api/backtest/batch/{market}", AnalysisHandlers2.BatchBacktest.class));
        r.add(Route.get("/api/backtest/batch/{market}/csv", AnalysisHandlers2.BatchBacktestCsv.class));

        // Portfolio
        r.add(Route.get("/api/portfolio", AnalysisHandlers2.PortfolioStateRoute.class));
        r.add(Route.post("/api/portfolio/execute", AnalysisHandlers2.PortfolioExecute.class));

        // Sentiment / Pulse
        r.add(Route.get("/api/sentiment/{market}", AnalysisHandlers2.Sentiment.class));
        r.add(Route.get("/api/pulse/{code}", AnalysisHandlers2.Pulse.class));

        // Watchlist overview
        r.add(Route.get("/api/watchlist/overview/{market}", AnalysisHandlers2.WatchlistOverview.class));

        // Stats / Latest
        r.add(Route.get("/api/analysis/stats", AnalysisHandlers2.Stats.class));
        r.add(Route.get("/api/analysis/latest", AnalysisHandlers2.Latest.class));

        // DAG / DataFeed / Health
        r.add(Route.get("/api/dag", AnalysisHandlers2.Dag.class));
        r.add(Route.get("/api/datafeed", AnalysisHandlers2.DataFeedInfo.class));
        r.add(Route.get("/api/health/all", AnalysisHandlers2.FullHealth.class));

        // Memory API
        r.add(Route.get("/api/memory", AnalysisHandlers2.MemoryList.class));
        r.add(Route.get("/api/memory/{code}", AnalysisHandlers2.MemoryGet.class));
        r.add(Route.post("/api/memory/{code}/reflect", AnalysisHandlers2.MemoryReflect.class));
        r.add(Route.delete("/api/memory/{code}", AnalysisHandlers2.MemoryDelete.class));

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
