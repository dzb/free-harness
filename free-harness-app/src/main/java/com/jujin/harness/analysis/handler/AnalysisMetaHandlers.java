package com.jujin.harness.analysis.handler;

import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

import static com.jujin.harness.market.DataUtils.queryParam;

/**
 * Basic health and search routes.
 */
public final class AnalysisMetaHandlers {

    private AnalysisMetaHandlers() {}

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

    /** GET /api/diagnosis/search?q= — 诊断历史全文搜索（FTS5 + CJK LIKE 兜底）。 */
    public static final class DiagnosisSearch implements RouteHandler {
        private final com.jujin.harness.diagnosis.store.DiagnosisSearchIndex index;
        public DiagnosisSearch(@Inject com.jujin.harness.diagnosis.store.DiagnosisSearchIndex index) {
            this.index = index;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String q = ctx.queryParam("q").orElse(null);
            if (q == null || q.isBlank()) {
                ctx.sendJson(400, java.util.Map.of("error", "q required")); return;
            }
            int limit = Math.min(30, ctx.queryParam("limit").map(Integer::parseInt).orElse(10));
            var results = index.search(q, limit);
            ctx.sendJson(200, java.util.Map.of(
                "query", q, "count", results.size(), "results", results));
        }
    }

    public static final class Search implements RouteHandler {
        private final StockInfoIndex idx;
        public Search(@Inject StockInfoIndex idx) { this.idx = idx; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String q = queryParam(ctx, "q");
            if (q == null || q.isBlank()) {
                ctx.sendJson(400, Map.of("error", "q required")); return;
            }
            int limit = Math.min(20, ctx.queryParam("limit").map(Integer::parseInt).orElse(10));
            var results = idx.search(q, limit).stream()
                .map(id -> {
                    var core = idx.getCore(id);
                    var m = new java.util.LinkedHashMap<String, Object>();
                    m.put("code", id.code());
                    m.put("name", id.name());
                    m.put("market", id.market().name());
                    if (core != null) {
                        m.put("exchange", core.exchange().name());
                        m.put("board", core.board().name());
                        m.put("area", core.area());
                    }
                    return m;
                })
                .toList();
            ctx.sendJson(200, Map.of("query", q, "count", results.size(), "results", results));
        }
    }
}
