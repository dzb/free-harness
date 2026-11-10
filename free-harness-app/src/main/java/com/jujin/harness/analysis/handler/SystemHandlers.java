package com.jujin.harness.analysis.handler;

import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.diagnosis.AnalyseGraph;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.diagnosis.persona.Analyst;
import com.jujin.harness.diagnosis.persona.AnalystFundamentals;
import com.jujin.harness.diagnosis.persona.AnalystHotMoney;
import com.jujin.harness.diagnosis.persona.AnalystLockup;
import com.jujin.harness.diagnosis.persona.AnalystMarket;
import com.jujin.harness.diagnosis.persona.AnalystNews;
import com.jujin.harness.diagnosis.persona.AnalystPolicy;
import com.jujin.harness.diagnosis.persona.AnalystSentiment;
import com.jujin.harness.diagnosis.persona.AssumptionExtractor;
import com.jujin.harness.diagnosis.persona.CatalystHunter;
import com.jujin.harness.diagnosis.store.DiagnosisStoreV2;
import com.jujin.harness.market.DataFeed;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.client.NewsClient;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.service.StockInfoIndex;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static com.jujin.harness.market.DataUtils.queryParam;

/**
 * 系统面路由（health / 诊断总览统计）。
 */
public final class SystemHandlers {

    private SystemHandlers() {}

    public static final class Health implements RouteHandler {
        private final LlmClient fast;
        private final LlmReadiness llm;
        public Health(@Inject("fast") LlmClient fast, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.fast = fast;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            boolean ready = fast != null;
            ctx.sendJson(200, Map.of(
                "analysis", ready ? "ready" : "disabled",
                "llm", ready ? "configured" : "missing",
                "markets", "CN"));
        }
    }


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
            m.put("markets", "CN");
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

}
