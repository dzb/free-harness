package com.jujin.harness.analysis.handler;

import com.jujin.harness.analyst.AnalyseGraph;
import com.jujin.harness.analyst.store.DiagnosisStoreV2;
import com.jujin.harness.data.DataUtils;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.service.WatchlistStore;
import com.jujin.harness.analyst.LlmReadiness;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.ArrayList;
import java.util.Map;
import static com.jujin.harness.analysis.handler.AnalysisSerialization.Serialize.decode;
import static com.jujin.harness.data.DataUtils.pathVar;
import static com.jujin.harness.data.DataUtils.queryParam;


/**
 * Batch diagnosis and rerun routes.
 */
public final class AnalysisDiagnosisHandlers {

    private AnalysisDiagnosisHandlers() {}

    public static final class BatchDiagnose implements RouteHandler {
        private final AnalyseGraph graph;
        private final WatchlistStore wl;
        private final LlmReadiness llm;
        public BatchDiagnose(@Inject AnalyseGraph graph, @Inject WatchlistStore wl, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.graph = graph; this.wl = wl;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            Market m = Market.valueOf(pathVar(ctx, "market").toUpperCase());
            var stocks = wl.load(m);
            String mode = queryParam(ctx, "mode");
            var results = new ArrayList<Map<String, Object>>();
            for (String code : stocks) {
                try {
                    var r = "light".equals(mode) ? graph.diagnoseLight(code, m)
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

    public static final class ReRun implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStoreV2 store;
        private final LlmReadiness llm;
        public ReRun(@Inject AnalyseGraph graph, @Inject DiagnosisStoreV2 store, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            String code = decode(pathVar(ctx, "code"));
            String mode = queryParam(ctx, "mode");
            Market market = Market.detect(code);
            var result = "light".equals(mode) ? graph.diagnoseLight(code, market)
                : graph.diagnose(code, market);
            store.save(result, market);
            ctx.sendJson(200, Map.of("rerun", code, "decision", result.decision().name(),
                "confidence", result.confidence(), "position", result.position()));
        }
    }
}
