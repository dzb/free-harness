package com.jujin.agent.analysis.handler;

import com.jujin.agent.analysis.*;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockNameIndex;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Inject;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Route handlers for AnalysisModule. Each inner class is a RouteHandler
 * with {@code @Inject} constructor — IoC container provides all dependencies.
 */
public final class AnalysisHandlers {

    private AnalysisHandlers() {}

    // ── Serialization helpers ───────────────────────────────

    public static final class Serialize {
        public static Map<String, Object> eventMap(DiagnosisEvent e) {
            var m = new LinkedHashMap<String, Object>();
            m.put("node", e.node()); m.put("status", e.status());
            m.put("label", e.label()); m.put("message", e.message());
            m.put("progress", e.progress());
            if (e.extra() != null && !e.extra().isEmpty()) m.put("extra", e.extra());
            return m;
        }
        public static String decode(String s) {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        }
    }

    // ── Metrics / Health ────────────────────────────────────

    public static final class Health implements RouteHandler {
        private final LlmClient fast;
        public Health(@Inject("fast") LlmClient fast) {
            this.fast = fast;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            boolean ready = fast != null;
            ctx.sendJson(200, Map.of(
                "analysis", ready ? "ready" : "disabled",
                "llm", ready ? "configured" : "missing",
                "markets", "CN,US,HK"));
        }
    }

    // ── Search ──────────────────────────────────────────────

    public static final class Search implements RouteHandler {
        private final StockNameIndex idx;
        public Search(@Inject StockNameIndex idx) { this.idx = idx; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String q = ctx.queryParam("q");
            if (q == null || q.isBlank()) {
                ctx.sendJson(400, Map.of("error", "q required")); return;
            }
            int limit = Math.min(20, ctx.queryParam("limit") != null
                ? Integer.parseInt(ctx.queryParam("limit")) : 10);
            var results = idx.search(q, limit).stream()
                .map(e -> Map.<String,Object>of("code", e.code(), "name", e.name(), "market", e.market().name()))
                .toList();
            ctx.sendJson(200, Map.of("query", q, "count", results.size(), "results", results));
        }
    }

    // ── History ─────────────────────────────────────────────

    public static final class History implements RouteHandler {
        private final DiagnosisStore store;
        public History(@Inject DiagnosisStore store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            int limit = ctx.queryParam("limit") != null
                ? Integer.parseInt(ctx.queryParam("limit")) : 10;
            ctx.sendJson(200, store.query(Serialize.decode(ctx.pathVar("code")), Math.min(limit, 50)));
        }
    }

    public static final class HistoryRange implements RouteHandler {
        private final DiagnosisStore store;
        public HistoryRange(@Inject DiagnosisStore store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String from = ctx.queryParam("from"); String to = ctx.queryParam("to");
            LocalDate f = from != null ? LocalDate.parse(from) : LocalDate.now().minusDays(7);
            LocalDate t = to != null ? LocalDate.parse(to) : LocalDate.now();
            ctx.sendJson(200, store.queryRange(f, t, 50));
        }
    }

    // ── Single diagnosis ────────────────────────────────────

    public static final class Diagnose implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStore store;
        public Diagnose(@Inject AnalyseGraph graph, @Inject DiagnosisStore store) {
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            long t0 = System.currentTimeMillis();
            String mode = ctx.queryParam("mode");
            String phil = ctx.queryParam("philosophy");
            var result = "light".equals(mode) ? graph.diagnoseLight(Serialize.decode(ctx.pathVar("code")), Market.CN)
                : "medium".equals(mode) ? graph.diagnoseMedium(Serialize.decode(ctx.pathVar("code")), Market.CN)
                : graph.diagnose(Serialize.decode(ctx.pathVar("code")), Market.CN);
            store.save(result, Market.CN);
            ctx.sendJson(200, result);
        }
    }

    // ── SSE streaming diagnosis ─────────────────────────────

    public static final class DiagnoseStream implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStore store;
        public DiagnoseStream(@Inject AnalyseGraph graph, @Inject DiagnosisStore store) {
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try (SseEmitter emitter = ctx.sse()) {
                String mode = ctx.queryParam("mode");
                String phil = ctx.queryParam("philosophy");
                String code = Serialize.decode(ctx.pathVar("code"));
                DiagnosisEvent.Listener listener = event -> {
                    synchronized (emitter) {
                        try { emitter.send(JsonUtils.stringify(Serialize.eventMap(event))); } catch (Exception ignored) {}
                    }
                };
                DiagnosisResult result;
                if ("light".equals(mode)) result = graph.diagnoseLight(code, Market.CN, listener, phil);
                else if ("medium".equals(mode)) result = graph.diagnoseMedium(code, Market.CN, listener, phil);
                else result = graph.diagnose(code, Market.CN, listener, phil);
                store.save(result, Market.CN);
            }
        }
    }

    // ── Trend ───────────────────────────────────────────────

    public static final class Trend implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisMemory memory;
        public Trend(@Inject AnalyseGraph graph, @Inject DiagnosisMemory memory) {
            this.graph = graph; this.memory = memory;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = Serialize.decode(ctx.pathVar("code"));
            Market market = Market.detect(code);
            var result = graph.diagnose(code, market);
            String prevCtx = memory.getPastContextForPrompt(code);
            boolean hasPrev = !prevCtx.isBlank();
            String trend = "首次诊股";
            if (hasPrev) {
                var prevDec = prevCtx.contains("BUY") || prevCtx.contains("OVERWEIGHT") ? "bullish"
                    : prevCtx.contains("SELL") || prevCtx.contains("UNDERWEIGHT") ? "bearish" : "neutral";
                var curDec = result.decision() == DiagnosisResult.Decision.BUY
                    || result.decision() == DiagnosisResult.Decision.OVERWEIGHT ? "bullish"
                    : result.decision() == DiagnosisResult.Decision.SELL
                    || result.decision() == DiagnosisResult.Decision.UNDERWEIGHT ? "bearish" : "neutral";
                trend = prevDec.equals(curDec) ? "维持" + prevDec : prevDec + "→" + curDec;
            }
            ctx.sendJson(200, Map.of("code", code, "decision", result.decision().name(),
                "confidence", result.confidence(), "position", result.position(),
                "trend", trend, "hasPrevious", hasPrev));
        }
    }

    // ── Report ──────────────────────────────────────────────

    public static final class Report implements RouteHandler {
        private final AnalyseGraph graph;
        public Report(@Inject AnalyseGraph graph) { this.graph = graph; }
        @Override public void handle(HttpContext ctx) throws Exception {
            ctx.sendJson(200, Map.of("html",
                ReportGenerator.toHtml(graph.diagnose(Serialize.decode(ctx.pathVar("code")), Market.CN))));
        }
    }
}
