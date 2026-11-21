package com.jujin.harness.app.ops.handler;
import com.jujin.harness.app.web.HandlerSupport;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.client.NewsClient;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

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
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            boolean ready = fast != null;
            ctx.sendJson(200, Map.of(
                "analysis", ready ? "ready" : "disabled",
                "llm", ready ? "configured" : "missing",
                "markets", "CN"));
        }
    }    public static final class Stats implements RouteHandler {
        private final DiagnosisMemory memory;
        public Stats(@Inject DiagnosisMemory memory) { this.memory = memory; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            var m = new LinkedHashMap<String, Object>();
            m.put("memoryEntries", memory.listEntries().size());
            m.put("markets", "CN");
            ctx.sendJson(200, m);
        }
    }

    public static final class FullHealth implements RouteHandler {
        private final JsonlDiagnosisStore store;
        private final NewsClient news;
        public FullHealth(@Inject JsonlDiagnosisStore store, @Inject NewsClient news) {
            this.store = store; this.news = news;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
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
