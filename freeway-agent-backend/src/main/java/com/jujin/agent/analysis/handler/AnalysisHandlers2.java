package com.jujin.agent.analysis.handler;

import com.jujin.agent.analysis.*;
import com.jujin.agent.analysis.analyst.*;
import com.jujin.agent.data.*;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.jujin.agent.analysis.handler.AnalysisHandlers.Serialize.decode;
import static com.jujin.agent.analysis.handler.AnalysisHandlers.Serialize.eventMap;

/**
 * Additional route handlers for AnalysisModule.
 * Separated from AnalysisHandlers.java for file size management.
 */
public final class AnalysisHandlers2 {

    private AnalysisHandlers2() {}

    // ── SSE streaming (US/HK) ───────────────────────────────

    private static DiagnosisResult streamDiagnosis(AnalyseGraph graph, HttpContext ctx, Market market,
                                        SseEmitter emitter) {
        String mode = ctx.queryParam("mode");
        String phil = ctx.queryParam("philosophy");
        DiagnosisEvent.Listener listener = event -> {
            synchronized (emitter) {
                try { emitter.send(JsonUtils.stringify(eventMap(event))); } catch (Exception ignored) {}
            }
        };
        String pathVar = market == Market.US ? "ticker" : "code";
        String ticker = decode(ctx.pathVar(pathVar));
        if ("light".equals(mode)) return graph.diagnoseLight(ticker, market, listener, phil);
        else if ("medium".equals(mode)) return graph.diagnoseMedium(ticker, market, listener, phil);
        else return graph.diagnose(ticker, market, listener, phil);
    }

    private static DiagnosisResult runDiagnosis(AnalyseGraph graph, HttpContext ctx, Market market) {
        String pathVar = market == Market.US ? "ticker" : "code";
        String ticker = decode(ctx.pathVar(pathVar));
        String mode = ctx.queryParam("mode");
        String phil = ctx.queryParam("philosophy");
        return "light".equals(mode) ? graph.diagnoseLight(ticker, market, null, phil)
            : "medium".equals(mode) ? graph.diagnoseMedium(ticker, market, null, phil)
            : graph.diagnose(ticker, market, null, phil);
    }

    // ── US Stream ───────────────────────────────────────────

    public static final class UsDiagnoseStream implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStore store;
        public UsDiagnoseStream(@Inject AnalyseGraph graph, @Inject DiagnosisStore store) {
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try (SseEmitter emitter = ctx.sse()) {
                var result = streamDiagnosis(graph, ctx, Market.US, emitter);
                store.save(result, Market.US);
            }
        }
    }

    public static final class HkDiagnoseStream implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStore store;
        public HkDiagnoseStream(@Inject AnalyseGraph graph, @Inject DiagnosisStore store) {
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try (SseEmitter emitter = ctx.sse()) {
                var result = streamDiagnosis(graph, ctx, Market.HK, emitter);
                store.save(result, Market.HK);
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
        private final FundamentalsClient fundClient;
        private final NewsClient newsClient;
        public Backtest(@Inject AnalyseGraph graph, @Inject KlineStore kline, @Inject FundamentalsClient fundClient, @Inject NewsClient newsClient) {
            this.graph = graph; this.kline = kline;
            this.fundClient = fundClient; this.newsClient = newsClient;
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
            var bt = new BacktestService(graph, kline, fundClient, newsClient);
            var stats = bt.run(code, Market.CN, from, to);
            var resp = new LinkedHashMap<String, Object>();
            resp.put("code", code); resp.put("from", from.toString()); resp.put("to", to.toString());
            resp.put("decision", !stats.results().isEmpty() ? stats.results().get(0).decision().name() : "");
            resp.put("confidence", !stats.results().isEmpty() ? String.valueOf(stats.results().get(0).confidence()) : "0");
            resp.put("totalRuns", stats.totalRuns()); resp.put("wins", stats.wins());
            resp.put("losses", stats.losses());
            resp.put("winRate", String.format("%.1f%%", stats.winRate() * 100));
            resp.put("avgReturn", String.format("%+.2f%%", stats.avgReturn() * 100));
            ctx.sendJson(200, resp);
        }
    }

    // ── Batch backtest ──────────────────────────────────────

    public static final class BatchBacktest implements RouteHandler {
        private final AnalyseGraph graph;
        private final KlineStore kline;
        private final WatchlistStore wl;
        private final FundamentalsClient fundClient;
        private final NewsClient newsClient;
        public BatchBacktest(@Inject AnalyseGraph graph, @Inject KlineStore kline,
                             @Inject WatchlistStore wl,
                             @Inject FundamentalsClient fundClient, @Inject NewsClient newsClient) {
            this.graph = graph; this.kline = kline; this.wl = wl;
            this.fundClient = fundClient; this.newsClient = newsClient;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = Market.valueOf(ctx.pathVar("market").toUpperCase());
            String fromStr = ctx.queryParam("from");
            String toStr = ctx.queryParam("to");
            LocalDate from = fromStr != null ? LocalDate.parse(fromStr) : LocalDate.now().minusMonths(1);
            LocalDate to = toStr != null ? LocalDate.parse(toStr) : LocalDate.now();
            var stocks = wl.load(m);

            var rows = new ArrayList<Map<String, Object>>();
            int totalWins = 0, totalRuns = 0;
            double totalReturn = 0;

            for (String code : stocks) {
                try {
                    var bt = new BacktestService(graph, kline, fundClient, newsClient);
                    var stats = bt.run(code, m, from, to);
                    if (stats.totalRuns() == 0) continue;
                    totalRuns += stats.totalRuns();
                    totalWins += stats.wins();
                    totalReturn += stats.avgReturn() * stats.totalRuns();
                    rows.add(Map.of(
                        "code", code,
                        "decision", !stats.results().isEmpty() ? stats.results().get(0).decision().name() : "",
                        "runs", stats.totalRuns(), "wins", stats.wins(),
                        "winRate", String.format("%.1f%%", stats.winRate() * 100),
                        "avgReturn", String.format("%+.2f%%", stats.avgReturn() * 100)));
                } catch (Exception e) {
                    rows.add(Map.of("code", code, "error", e.getMessage()));
                }
            }

            double overallWinRate = totalRuns > 0 ? (double) totalWins / totalRuns * 100 : 0;
            double overallReturn = totalRuns > 0 ? totalReturn / totalRuns : 0;

            var resp = new LinkedHashMap<String, Object>();
            resp.put("market", m.name()); resp.put("from", from.toString()); resp.put("to", to.toString());
            resp.put("stocks", rows.size());
            resp.put("totalRuns", totalRuns); resp.put("totalWins", totalWins);
            resp.put("overallWinRate", String.format("%.1f%%", overallWinRate));
            resp.put("overallReturn", String.format("%+.2f%%", overallReturn));
            resp.put("results", rows);
            ctx.sendJson(200, resp);
        }
    }

    // ── Batch backtest CSV ───────────────────────────────

    public static final class BatchBacktestCsv implements RouteHandler {
        private final AnalyseGraph graph;
        private final KlineStore kline;
        private final WatchlistStore wl;
        private final FundamentalsClient fundClient;
        private final NewsClient newsClient;
        public BatchBacktestCsv(@Inject AnalyseGraph graph, @Inject KlineStore kline,
                                @Inject WatchlistStore wl,
                                @Inject FundamentalsClient fundClient, @Inject NewsClient newsClient) {
            this.graph = graph; this.kline = kline; this.wl = wl;
            this.fundClient = fundClient; this.newsClient = newsClient;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            Market m = Market.valueOf(ctx.pathVar("market").toUpperCase());
            String fromStr = ctx.queryParam("from");
            String toStr = ctx.queryParam("to");
            LocalDate from = fromStr != null ? LocalDate.parse(fromStr) : LocalDate.now().minusMonths(1);
            LocalDate to = toStr != null ? LocalDate.parse(toStr) : LocalDate.now();
            var sb = new StringBuilder("code,decision,runs,wins,winRate,avgReturn\n");
            for (String code : wl.load(m)) {
                try {
                    var bt = new BacktestService(graph, kline, fundClient, newsClient);
                    var stats = bt.run(code, m, from, to);
                    if (stats.totalRuns() == 0) continue;
                    String dec = !stats.results().isEmpty() ? stats.results().get(0).decision().name() : "";
                    sb.append(code).append(",").append(dec)
                        .append(",").append(stats.totalRuns()).append(",").append(stats.wins())
                        .append(",").append(String.format("%.1f%%", stats.winRate() * 100))
                        .append(",").append(String.format("%+.2f%%", stats.avgReturn() * 100))
                        .append("\n");
                } catch (Exception e) {
                    sb.append(code).append(",error,,,,\n");
                }
            }
            ctx.sendJson(200, Map.of("csv", sb.toString(), "count", wl.load(m).size()));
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
        private final DataFeed feed;
        private final DiagnosisStore store;
        public Pulse(@Inject DataFeed feed, @Inject DiagnosisStore store) {
            this.feed = feed; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = decode(ctx.pathVar("code"));
            Market market = Market.detect(code);
            var pulse = new LinkedHashMap<String, Object>();
            pulse.put("code", code); pulse.put("market", market.name());
            try {
                var items = feed.fetch(DataTopic.QUOTE, code, market);
                if (!items.isEmpty()) pulse.put("quote", items.get(0).content());
            } catch (Exception ignored) {}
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

    // ── Portfolio ───────────────────────────────────────

    public static final class PortfolioStateRoute implements RouteHandler {
        private final PortfolioService pf;
        public PortfolioStateRoute(@Inject PortfolioService pf) { this.pf = pf; }
        @Override public void handle(HttpContext ctx) throws Exception {
            var s = pf.state();
            ctx.sendJson(200, Map.of("cash", s.cash().toString(),
                "holdings", s.holdings().stream().map(h -> Map.of(
                    "code", h.code(), "name", h.name(), "shares", h.shares(),
                    "costBasis", h.costBasis().toString())).toList(),
                "trades", s.trades().size(),
                "pnl", String.format("%.2f", s.pnl()),
                "pnlPct", String.format("%+.2f%%", s.pnlPct())));
        }
    }

    public static final class PortfolioExecute implements RouteHandler {
        private final AnalyseGraph graph;
        private final PortfolioService pf;
        private final TencentQuoteClient tc;
        public PortfolioExecute(@Inject AnalyseGraph graph, @Inject PortfolioService pf,
                                 @Inject TencentQuoteClient tc) {
            this.graph = graph; this.pf = pf; this.tc = tc;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = ctx.queryParam("code");
            if (code == null) { ctx.sendJson(400, Map.of("error", "code required")); return; }
            Market market = Market.detect(code);
            var result = graph.diagnose(code, market);
            var price = tc.fetchOne(code, market);
            var trade = pf.execute(result, price != null ? price.curPrice() : null, market);
            ctx.sendJson(200, Map.of("trade", trade != null ? trade.decision().name() : "HOLD",
                "cash", pf.state().cash().toString()));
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
            m.put("memoryEntries", memory.listEntries().size());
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
                "light", List.of("collect",MarketAnalyst.ROLE,FundamentalsAnalyst.ROLE,SentimentAnalyst.ROLE,NewsAnalyst.ROLE,PolicyAnalyst.ROLE,LockupAnalyst.ROLE,HotMoneyAnalyst.ROLE,"quality_gate","assumptions","manager","pm"),
                "medium", List.of("collect",MarketAnalyst.ROLE,FundamentalsAnalyst.ROLE,SentimentAnalyst.ROLE,NewsAnalyst.ROLE,PolicyAnalyst.ROLE,LockupAnalyst.ROLE,HotMoneyAnalyst.ROLE,"quality_gate","assumptions","catalyst","manager","bull-0","bear-0","pm"),
                "full", List.of("collect",MarketAnalyst.ROLE,FundamentalsAnalyst.ROLE,SentimentAnalyst.ROLE,NewsAnalyst.ROLE,PolicyAnalyst.ROLE,LockupAnalyst.ROLE,HotMoneyAnalyst.ROLE,"quality_gate","assumptions","catalyst","manager","bull-0","bear-0","bull-1","bear-1","bull-2","bear-2","plan","trader","risk-agg-0","risk-con-0","risk-neu-0","risk-agg-1","risk-con-1","risk-neu-1","pm"),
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

    // ═══════════════════════════════════════════════════════════════
    // Memory API
    // ═══════════════════════════════════════════════════════════════

    /** GET /api/memory — list all memory entries. */
    public static final class MemoryList implements RouteHandler {
        private final DiagnosisMemory memory;
        public MemoryList(@Inject DiagnosisMemory memory) { this.memory = memory; }
        @Override public void handle(HttpContext ctx) throws Exception {
            var list = memory.listEntries().stream().map(e -> {
                var m = new LinkedHashMap<String, Object>();
                m.put("ticker", e.ticker()); m.put("market", e.market());
                m.put("date", e.date()); m.put("decision", e.decision());
                m.put("confidence", e.confidence()); m.put("pending", e.pending());
                m.put("rawReturn", e.rawReturn() != null ? e.rawReturn() : "");
                m.put("alphaReturn", e.alphaReturn() != null ? e.alphaReturn() : "");
                m.put("holdingDays", e.holdingDays() != null ? e.holdingDays() : "");
                m.put("reflection", e.reflection() != null ? e.reflection() : "");
                return m;
            }).toList();
            ctx.sendJson(200, Map.of("count", list.size(), "entries", list));
        }
    }

    /** GET /api/memory/{code} — view a single memory entry. */
    public static final class MemoryGet implements RouteHandler {
        private final DiagnosisMemory memory;
        public MemoryGet(@Inject DiagnosisMemory memory) { this.memory = memory; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = decode(ctx.pathVar("code")).toUpperCase();
            var entry = memory.getEntry(code);
            if (entry == null) {
                ctx.sendJson(404, Map.of("error", "No memory entry for " + code));
                return;
            }
            var m = new LinkedHashMap<String, Object>();
            m.put("ticker", entry.ticker()); m.put("date", entry.date());
            m.put("decision", entry.decision()); m.put("confidence", entry.confidence());
            m.put("position", entry.position()); m.put("reasoning", entry.reasoning());
            m.put("pending", entry.pending());
            m.put("rawReturn", entry.rawReturn() != null ? entry.rawReturn() : "");
            m.put("alphaReturn", entry.alphaReturn() != null ? entry.alphaReturn() : "");
            m.put("holdingDays", entry.holdingDays() != null ? entry.holdingDays() : "");
            m.put("reflection", entry.reflection() != null ? entry.reflection() : "");
            ctx.sendJson(200, m);
        }
    }

    /** POST /api/memory/{code}/reflect — manually trigger reflection on pending entry. */
    public static final class MemoryReflect implements RouteHandler {
        private final DiagnosisMemory memory;
        private final AnalyseGraph graph;
        public MemoryReflect(@Inject DiagnosisMemory memory, @Inject AnalyseGraph graph) {
            this.memory = memory; this.graph = graph;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = decode(ctx.pathVar("code")).toUpperCase();
            String marketStr = ctx.queryParam("market");
            Market market = marketStr != null ? Market.valueOf(marketStr.toUpperCase()) : Market.detect(code);
            var pending = memory.getEntry(code);
            if (pending == null) {
                ctx.sendJson(404, Map.of("error", "No memory entry for " + code));
                return;
            }
            if (!pending.pending()) {
                ctx.sendJson(200, Map.of("message", "Already resolved", "entry", Map.of(
                    "ticker", pending.ticker(), "rawReturn", pending.rawReturn(),
                    "reflection", pending.reflection())));
                return;
            }
            graph.resolvePending(code, market, pending);
            var resolved = memory.getEntry(code);
            ctx.sendJson(200, Map.of("message", "Reflection complete",
                "rawReturn", resolved != null ? resolved.rawReturn() : "N/A",
                "alphaReturn", resolved != null ? resolved.alphaReturn() : "N/A",
                "reflection", resolved != null ? resolved.reflection() : "N/A"));
        }
    }

    /** DELETE /api/memory/{code} — remove a memory entry. */
    public static final class MemoryDelete implements RouteHandler {
        private final DiagnosisMemory memory;
        public MemoryDelete(@Inject DiagnosisMemory memory) { this.memory = memory; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = decode(ctx.pathVar("code")).toUpperCase();
            boolean existed = memory.deleteEntry(code);
            if (existed) ctx.sendJson(200, Map.of("message", "Deleted memory for " + code));
            else ctx.sendJson(404, Map.of("error", "No memory entry for " + code));
        }
    }
}
