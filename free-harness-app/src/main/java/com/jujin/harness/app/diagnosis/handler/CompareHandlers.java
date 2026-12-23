package com.jujin.harness.app.diagnosis.handler;
import com.jujin.harness.app.web.HandlerSupport;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack;
import com.jujin.harness.app.diagnosis.AnalysisEvidenceService;
import com.jujin.harness.diagnosis.DiagnosisGraph;
import com.jujin.harness.market.Market;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.ArrayList;
import java.util.Map;


/**
 * Cross-stock comparison route.
 */
public final class CompareHandlers {

    private CompareHandlers() {}

    public static final class Compare implements RouteHandler {
        private final DiagnosisGraph graph;
        private final LlmReadiness llm;
        private final AnalysisEvidenceService evidence;
        public Compare(@Inject DiagnosisGraph graph, @Inject LlmReadiness llm,
                       @Inject AnalysisEvidenceService evidence) {
            this.llm = llm; this.graph = graph; this.evidence = evidence;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            String raw = queryParam(ctx, "codes");
            if (raw == null || raw.isBlank()) {
                ctx.sendJson(400, Map.of("error", "codes required")); return;
            }
            String[] codes = raw.split(",");
            Market mkt = Market.detect(codes[0].trim());
            var results = new ArrayList<Map<String, Object>>();
            for (String code : codes) {
                try {
                    String ticker = code.trim();
                    AnalysisEvidencePack pack = evidence.buildSafe(ticker, mkt, graph.defaultStyleId());
                    var r = graph.diagnose(ticker, mkt, null, graph.defaultStyleId(), null, null, pack);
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
