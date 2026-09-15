package com.jujin.harness.analysis.handler;

import com.jujin.harness.analyst.AnalyseGraph;
import com.jujin.harness.analyst.analyst.Analyst;
import com.jujin.harness.analyst.analyst.AnalystFundamentals;
import com.jujin.harness.analyst.analyst.AnalystHotMoney;
import com.jujin.harness.analyst.analyst.AnalystLockup;
import com.jujin.harness.analyst.analyst.AnalystMarket;
import com.jujin.harness.analyst.analyst.AnalystNews;
import com.jujin.harness.analyst.analyst.AnalystPolicy;
import com.jujin.harness.analyst.analyst.AnalystSentiment;
import com.jujin.harness.analyst.analyst.AssumptionExtractor;
import com.jujin.harness.analyst.analyst.CatalystHunter;
import com.jujin.harness.analyst.memory.DiagnosisMemory;
import com.jujin.harness.analyst.store.DiagnosisStoreV2;
import com.jujin.harness.data.client.NewsClient;
import com.jujin.harness.data.DataFeed;
import com.jujin.harness.data.DataUtils;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.model.DataItem;
import com.jujin.harness.analyst.LlmReadiness;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static com.jujin.harness.data.DataUtils.queryParam;


/**
 * System-level routes for status, DAG, and diagnostics metadata.
 */
public final class AnalysisSystemHandlers {

    private AnalysisSystemHandlers() {}

    public static final class Latest implements RouteHandler {
        private final DiagnosisStoreV2 store;
        public Latest(@Inject DiagnosisStoreV2 store) { this.store = store; }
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
        private final DiagnosisStoreV2 store;
        private final NewsClient news;
        public FullHealth(@Inject DiagnosisStoreV2 store, @Inject NewsClient news) {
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
        private final AnalyseGraph graph;
        private final LlmReadiness llm;
        public Dag(@Inject AnalyseGraph graph, @Inject LlmReadiness llm) { this.llm = llm; this.graph = graph; }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            var g = graph.buildGraph();
            String puml = g.toPlantUml();
            ctx.setHeader("Content-Type", "text/plain;charset=utf-8");
            ctx.send(200, puml);
        }
    }

    public static final class DataFeedInfo implements RouteHandler {
        private final DataFeed dataFeed;
        private final LlmReadiness llm;
        public DataFeedInfo(@Inject DataFeed dataFeed, @Inject LlmReadiness llm) { this.llm = llm; this.dataFeed = dataFeed; }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            if ("adapters".equals(queryParam(ctx, "detail"))) {
                ctx.sendJson(200, dataFeed.adapterHealth());
                return;
            }
            var health = dataFeed.healthCheck();
            var info = new LinkedHashMap<String, Object>();
            info.put("markets", List.of("CN","US","HK"));
            info.put("adapterCount", health.size());
            info.put("topics", health);
            ctx.sendJson(200, info);
        }
    }
}
