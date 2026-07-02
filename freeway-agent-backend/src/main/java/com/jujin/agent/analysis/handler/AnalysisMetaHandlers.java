package com.jujin.agent.analysis.handler;

import com.jujin.agent.analysis.LlmClient;
import com.jujin.agent.data.StockNameIndex;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

import static com.jujin.agent.data.DataUtils.queryParam;

/**
 * Basic health and search routes.
 */
public final class AnalysisMetaHandlers {

    private AnalysisMetaHandlers() {}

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

    public static final class Search implements RouteHandler {
        private final StockNameIndex idx;
        public Search(@Inject StockNameIndex idx) { this.idx = idx; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String q = queryParam(ctx, "q");
            if (q == null || q.isBlank()) {
                ctx.sendJson(400, Map.of("error", "q required")); return;
            }
            int limit = Math.min(20, ctx.queryParam("limit").map(Integer::parseInt).orElse(10));
            var results = idx.search(q, limit).stream()
                .map(e -> Map.<String,Object>of("code", e.code(), "name", e.name(), "market", e.market().name()))
                .toList();
            ctx.sendJson(200, Map.of("query", q, "count", results.size(), "results", results));
        }
    }
}
