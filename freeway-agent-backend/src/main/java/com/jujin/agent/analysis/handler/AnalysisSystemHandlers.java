package com.jujin.agent.analysis.handler;

import com.jujin.agent.analysis.*;
import com.jujin.agent.analysis.analyst.*;
import com.jujin.agent.data.*;
import com.jujin.agent.data.model.DataItem;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.jujin.agent.data.DataUtils.queryParam;

/**
 * System-level routes for status, DAG, and diagnostics metadata.
 */
public final class AnalysisSystemHandlers {

    private AnalysisSystemHandlers() {}

    public static final class Latest implements RouteHandler {
        private final DiagnosisStore store;
        public Latest(@Inject DiagnosisStore store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String date = queryParam(ctx, "date");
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
                "light", List.of("collect",MarketAnalyst.ROLE,FundamentalsAnalyst.ROLE,SentimentAnalyst.ROLE,NewsAnalyst.ROLE,PolicyAnalyst.ROLE,LockupAnalyst.ROLE,HotMoneyAnalyst.ROLE,"quality_gate","assumptions","catalyst","manager","pm"),
                "full", List.of("collect",MarketAnalyst.ROLE,FundamentalsAnalyst.ROLE,SentimentAnalyst.ROLE,NewsAnalyst.ROLE,PolicyAnalyst.ROLE,LockupAnalyst.ROLE,HotMoneyAnalyst.ROLE,"quality_gate","assumptions","catalyst","manager","bull_0","bear_0","bull_1","bear_1","bull_2","bear_2","plan","trader","risk_agg_0","risk_con_0","risk_neu_0","risk_agg_1","risk_con_1","risk_neu_1","pm"),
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
