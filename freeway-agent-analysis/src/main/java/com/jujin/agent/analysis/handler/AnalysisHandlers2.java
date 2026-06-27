package com.jujin.agent.analysis.handler;

import com.jujin.agent.analysis.*;
import com.jujin.agent.data.*;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.*;

import static com.jujin.agent.analysis.handler.AnalysisHandlers.Serialize.*;

/**
 * Additional route handlers for AnalysisModule.
 * Separated from AnalysisHandlers.java for file size management.
 */
public final class AnalysisHandlers2 {

    private AnalysisHandlers2() {}

    // ── SSE streaming (US/HK) ───────────────────────────────

    private static void streamDiagnosis(AnalyseGraph graph, HttpContext ctx, Market market,
                                        SseEmitter emitter) {
        String mode = ctx.queryParam("mode");
        DiagnosisEvent.Listener listener = event -> {
            synchronized (emitter) {
                try { emitter.send(JsonUtils.stringify(eventMap(event))); } catch (Exception ignored) {}
            }
        };
        String pathVar = market == Market.US ? "ticker" : "code";
        String ticker = decode(ctx.pathVar(pathVar));
        if ("light".equals(mode)) graph.diagnoseLight(ticker, market, listener);
        else if ("medium".equals(mode)) graph.diagnoseMedium(ticker, market, listener);
        else graph.diagnose(ticker, market, listener);
    }

    private static DiagnosisResult runDiagnosis(AnalyseGraph graph, HttpContext ctx, Market market) {
        String pathVar = market == Market.US ? "ticker" : "code";
        String ticker = decode(ctx.pathVar(pathVar));
        String mode = ctx.queryParam("mode");
        return "light".equals(mode) ? graph.diagnoseLight(ticker, market)
            : "medium".equals(mode) ? graph.diagnoseMedium(ticker, market)
            : graph.diagnose(ticker, market);
    }

    // ── US Stream ───────────────────────────────────────────

    public static final class UsDiagnoseStream implements RouteHandler {
        private final AnalyseGraph graph;
        public UsDiagnoseStream(@Inject AnalyseGraph graph) { this.graph = graph; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try (SseEmitter emitter = ctx.sse()) {
                streamDiagnosis(graph, ctx, Market.US, emitter);
            }
        }
    }

    public static final class HkDiagnoseStream implements RouteHandler {
        private final AnalyseGraph graph;
        public HkDiagnoseStream(@Inject AnalyseGraph graph) { this.graph = graph; }
        @Override public void handle(HttpContext ctx) throws Exception {
            try (SseEmitter emitter = ctx.sse()) {
                streamDiagnosis(graph, ctx, Market.HK, emitter);
            }
        }
    }

    // ── US/HK Single diagnosis ──────────────────────────────

    public static final class UsDiagnose implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStore store;
        public UsDiagnose(@Inject AnalyseGraph graph, @Inject DiagnosisStore store) {
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            var result = runDiagnosis(graph, ctx, Market.US);
            store.save(result, Market.US);
            ctx.sendJson(200, result);
        }
    }

    public static final class HkDiagnose implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStore store;
        public HkDiagnose(@Inject AnalyseGraph graph, @Inject DiagnosisStore store) {
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            var result = runDiagnosis(graph, ctx, Market.HK);
            store.save(result, Market.HK);
            ctx.sendJson(200, result);
        }
    }

    // ── Backtest ────────────────────────────────────────────

    public static final class Backtest implements RouteHandler {
        private final AnalyseGraph graph;
        private final KlineStore kline;
        public Backtest(@Inject AnalyseGraph graph, @Inject KlineStore kline) {
            this.graph = graph; this.kline = kline;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = decode(ctx.pathVar("code"));
            String fromStr = ctx.queryParam("from");
            String toStr = ctx.queryParam("to");
            LocalDate from = fromStr != null ? LocalDate.parse(fromStr) : LocalDate.now().minusMonths(1);
            LocalDate to = toStr != null ? LocalDate.parse(toStr) : LocalDate.now();
            Market market = Market.detect(code);
            if (market != Market.CN) {
                ctx.sendJson(400, Map.of("error", "Backtest only supports A-shares")); return;
            }
            var bt = new BacktestService(graph, kline);
            var stats = bt.run(code, Market.CN, from, to);
            var resp = new LinkedHashMap<String, Object>();
            resp.put("code", code); resp.put("from", from.toString()); resp.put("to", to.toString());
            resp.put("totalRuns", stats.totalRuns()); resp.put("wins", stats.wins());
            resp.put("losses", stats.losses());
            resp.put("winRate", String.format("%.1f%%", stats.winRate() * 100));
            resp.put("avgReturn", String.format("%+.2f%%", stats.avgReturn() * 100));
            ctx.sendJson(200, resp);
        }
    }

    // ── Compare ─────────────────────────────────────────────

    public static final class Compare implements RouteHandler {
        private final AnalyseGraph graph;
        public Compare(@Inject AnalyseGraph graph) { this.graph = graph; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String raw = ctx.queryParam("codes");
            if (raw == null || raw.isBlank()) {
                ctx.sendJson(400, Map.of("error", "codes required")); return;
            }
            String[] codes = raw.split(",");
            Market mkt = Market.detect(codes[0].trim());
            var results = new ArrayList<Map<String, Object>>();
            for (String code : codes) {
                try {
                    var r = graph.diagnose(code.trim(), mkt);
                    results.add(Map.of("code", r.ticker(), "name", r.tickerName(),
                        "decision", r.decision().name(), "confidence", r.confidence(),
                        "position", r.position()));
                } catch (Exception e) {
                    results.add(Map.of("code", code, "error", (Object) e.getMessage()));
                }
            }
            ctx.sendJson(200, Map.of("stocks", results));
        }
    }

    // ── Batch watchlist diagnosis ───────────────────────────

    public static final class BatchDiagnose implements RouteHandler {
        private final AnalyseGraph graph;
        private final WatchlistStore wl;
        public BatchDiagnose(@Inject AnalyseGraph graph, @Inject WatchlistStore wl) {
            this.graph = graph; this.wl = wl;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = Market.valueOf(ctx.pathVar("market").toUpperCase());
            var stocks = wl.load(m);
            String mode = ctx.queryParam("mode");
            var results = new ArrayList<Map<String, Object>>();
            for (String code : stocks) {
                try {
                    var r = "light".equals(mode) ? graph.diagnoseLight(code, m)
                        : "medium".equals(mode) ? graph.diagnoseMedium(code, m)
                        : graph.diagnose(code, m);
                    results.add(Map.of("code", r.ticker(), "name", r.tickerName(),
                        "decision", r.decision().name(), "confidence", r.confidence(),
                        "position", r.position()));
                } catch (Exception e) {
                    results.add(Map.of("code", code, "error", e.getMessage()));
                }
            }
            ctx.sendJson(200, Map.of("market", m.name(), "count", results.size(), "results", results));
        }
    }

    // ── Re-run ──────────────────────────────────────────────

    public static final class ReRun implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStore store;
        public ReRun(@Inject AnalyseGraph graph, @Inject DiagnosisStore store) {
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = decode(ctx.pathVar("code"));
            String mode = ctx.queryParam("mode");
            Market market = Market.detect(code);
            var result = "light".equals(mode) ? graph.diagnoseLight(code, market)
                : "medium".equals(mode) ? graph.diagnoseMedium(code, market)
                : graph.diagnose(code, market);
            store.save(result, market);
            ctx.sendJson(200, Map.of("rerun", code, "decision", result.decision().name(),
                "confidence", result.confidence(), "position", result.position()));
        }
    }

    // ── Sentiment ───────────────────────────────────────────

    public static final class Sentiment implements RouteHandler {
        private final WatchlistStore wl;
        private final DiagnosisStore store;
        public Sentiment(@Inject WatchlistStore wl, @Inject DiagnosisStore store) {
            this.wl = wl; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = Market.valueOf(ctx.pathVar("market").toUpperCase());
            var stocks = wl.load(m);
            int bullish = 0, bearish = 0, total = 0;
            for (String code : stocks) {
                var h = store.query(code, 1);
                if (h.isEmpty()) continue; total++;
                String dec = (String) h.get(0).get("decision");
                if ("BUY".equals(dec) || "OVERWEIGHT".equals(dec)) bullish++;
                else if ("SELL".equals(dec) || "UNDERWEIGHT".equals(dec)) bearish++;
            }
            double pct = total > 0 ? (double) bullish / total * 100 : 0;
            ctx.sendJson(200, Map.of("market", m.name(), "total", total,
                "bullish", bullish, "bearish", bearish, "neutral", total - bullish - bearish,
                "temperature", pct > 60 ? "偏热" : pct > 40 ? "中性" : "偏冷",
                "bullRatio", String.format("%.0f%%", pct)));
        }
    }

    // ── Pulse / Overview ────────────────────────────────────

    public static final class Pulse implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStore store;
        public Pulse(@Inject AnalyseGraph graph, @Inject DiagnosisStore store) {
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = decode(ctx.pathVar("code"));
            Market market = Market.detect(code);
            var pulse = new LinkedHashMap<String, Object>();
            pulse.put("code", code); pulse.put("market", market.name());
            var items = graph.getLastDataItems();
            var quoteItem = items.stream()
                .filter(i -> i.category() == DataCategory.MARKET).findFirst();
            quoteItem.ifPresent(i -> pulse.put("quote", i.content()));
            var history = store.query(code, 1);
            if (!history.isEmpty()) pulse.put("lastDiagnosis", history.get(0));
            ctx.sendJson(200, pulse);
        }
    }

    public static final class WatchlistOverview implements RouteHandler {
        private final WatchlistStore wl;
        private final TencentQuoteClient tc;
        private final DiagnosisStore store;
        public WatchlistOverview(@Inject WatchlistStore wl, @Inject TencentQuoteClient tc,
                                 @Inject DiagnosisStore store) {
            this.wl = wl; this.tc = tc; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = Market.valueOf(ctx.pathVar("market").toUpperCase());
            var stocks = wl.load(m);
            var overview = new ArrayList<Map<String, Object>>();
            for (String code : stocks) {
                try {
                    var q = tc.fetchOne(code, m);
                    var history = store.query(code, 1);
                    var item = new LinkedHashMap<String, Object>();
                    item.put("code", code);
                    if (q != null) {
                        item.put("name", q.name()); item.put("price", q.curPrice());
                        item.put("changePct", q.changePctComputed()); item.put("pe", q.pe());
                    }
                    if (!history.isEmpty()) {
                        item.put("lastDecision", history.get(0).get("decision"));
                        item.put("lastDate", history.get(0).get("date"));
                    }
                    overview.add(item);
                } catch (Exception e) {
                    overview.add(Map.of("code", code, "error", e.getMessage()));
                }
            }
            ctx.sendJson(200, Map.of("market", m.name(), "count", overview.size(), "stocks", overview));
        }
    }

    // ── Latest / Stats / Health / DAG ───────────────────────

    public static final class Latest implements RouteHandler {
        private final DiagnosisStore store;
        public Latest(@Inject DiagnosisStore store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String date = ctx.queryParam("date");
            LocalDate d = date != null ? LocalDate.parse(date) : LocalDate.now();
            var results = store.queryRange(d.minusDays(1), d, 50);
            var summary = new LinkedHashMap<String, Object>();
            long buys = results.stream().filter(r ->
                "BUY".equals(r.get("decision")) || "OVERWEIGHT".equals(r.get("decision"))).count();
            long sells = results.stream().filter(r ->
                "SELL".equals(r.get("decision")) || "UNDERWEIGHT".equals(r.get("decision"))).count();
            summary.put("total", results.size()); summary.put("buys", buys);
            summary.put("holds", results.size() - buys - sells); summary.put("sells", sells);
            summary.put("results", results);
            ctx.sendJson(200, summary);
        }
    }

    public static final class Stats implements RouteHandler {
        private final DiagnosisMemory memory;
        public Stats(@Inject DiagnosisMemory memory) { this.memory = memory; }
        @Override public void handle(HttpContext ctx) throws Exception {
            var m = new LinkedHashMap<String, Object>();
            m.put("memoryEntries", memory.getPastContextFull("__ALL__").length());
            m.put("markets", "CN,US,HK");
            ctx.sendJson(200, m);
        }
    }

    public static final class FullHealth implements RouteHandler {
        private final DiagnosisStore store;
        private final NewsClient news;
        public FullHealth(@Inject DiagnosisStore store, @Inject NewsClient news) {
            this.store = store; this.news = news;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            var h = new LinkedHashMap<String, Object>();
            h.put("server", "running");
            try { store.query("600519", 1); h.put("kline_store", "ok"); }
            catch (Exception e) { h.put("kline_store", e.getMessage()); }
            try { news.fetch("600519", "贵州茅台", Market.CN); h.put("news_cn", "ok"); }
            catch (Exception e) { h.put("news_cn", e.getMessage()); }
            ctx.sendJson(200, h);
        }
    }

    public static final class Dag implements RouteHandler {
        @Override public void handle(HttpContext ctx) throws Exception {
            ctx.sendJson(200, Map.of(
                "light", List.of("collect","market","fundamentals","sentiment","news","policy","lockup","hotMoney","qualityGate","manager","pm"),
                "medium", List.of("collect","market","fundamentals","sentiment","news","policy","lockup","hotMoney","qualityGate","manager","bull0","bear0","pm"),
                "full", List.of("collect","market","fundamentals","sentiment","news","policy","lockup","hotMoney","qualityGate","manager","bull0","bear0","bull1","bear1","bull2","bear2","plan","trader","riskAgg0","riskCon0","riskNeu0","riskAgg1","riskCon1","riskNeu1","pm"),
                "debateRounds", 3, "riskRounds", 2));
        }
    }

    public static final class DataFeedInfo implements RouteHandler {
        private final AnalyseGraph graph;
        public DataFeedInfo(@Inject AnalyseGraph graph) { this.graph = graph; }
        @Override public void handle(HttpContext ctx) throws Exception {
            var items = graph.getLastDataItems();
            var topics = new LinkedHashMap<String, Object>();
            for (var item : items) topics.putIfAbsent(item.subCategory(), item.source());
            var info = new LinkedHashMap<String, Object>();
            info.put("markets", List.of("CN","US","HK"));
            info.put("adapterCount", topics.size());
            info.put("lastItemCount", items.size());
            info.put("topics", topics);
            ctx.sendJson(200, info);
        }
    }
}
