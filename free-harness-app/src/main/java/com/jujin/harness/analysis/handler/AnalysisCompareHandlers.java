package com.jujin.harness.analysis.handler;

import com.jujin.harness.diagnosis.AnalyseGraph;
import com.jujin.harness.market.Market;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.Map;

import static com.jujin.harness.market.DataUtils.queryParam;

/**
 * Cross-stock comparison route.
 */
public final class AnalysisCompareHandlers {

    private AnalysisCompareHandlers() {}

    public static final class Compare implements RouteHandler {
        private final AnalyseGraph graph;
        private final LlmReadiness llm;
        public Compare(@Inject AnalyseGraph graph, @Inject LlmReadiness llm) { this.llm = llm; this.graph = graph; }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            String raw = queryParam(ctx, "codes");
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
}
