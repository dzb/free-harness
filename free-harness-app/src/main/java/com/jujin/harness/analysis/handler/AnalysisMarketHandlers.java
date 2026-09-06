package com.jujin.harness.analysis.handler;

import com.jujin.harness.analyst.AnalyseGraph;
import com.jujin.harness.analyst.store.DiagnosisStoreV2;
import com.jujin.harness.data.DataUtils;
import com.jujin.harness.data.Market;
import com.jujin.harness.analyst.LlmReadiness;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;
import static com.jujin.harness.data.DataUtils.pathVar;


/**
 * US/HK diagnosis routes.
 */
public final class AnalysisMarketHandlers {

    private AnalysisMarketHandlers() {}

    public static final class UsDiagnoseStream implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStoreV2 store;
        private final LlmReadiness llm;
        public UsDiagnoseStream(@Inject AnalyseGraph graph, @Inject DiagnosisStoreV2 store, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            try (SseEmitter emitter = ctx.sse()) {
                var result = AnalysisDiagnosisSupport.streamDiagnosis(graph, ctx, Market.US, emitter);
                store.save(result, Market.US);
            }
        }
    }

    public static final class HkDiagnoseStream implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStoreV2 store;
        private final LlmReadiness llm;
        public HkDiagnoseStream(@Inject AnalyseGraph graph, @Inject DiagnosisStoreV2 store, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            try (SseEmitter emitter = ctx.sse()) {
                var result = AnalysisDiagnosisSupport.streamDiagnosis(graph, ctx, Market.HK, emitter);
                store.save(result, Market.HK);
            }
        }
    }

    public static final class UsDiagnose implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStoreV2 store;
        private final LlmReadiness llm;
        public UsDiagnose(@Inject AnalyseGraph graph, @Inject DiagnosisStoreV2 store, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            var result = AnalysisDiagnosisSupport.runDiagnosis(graph, ctx, Market.US);
            store.save(result, Market.US);
            ctx.sendJson(200, result);
        }
    }

    public static final class HkDiagnose implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStoreV2 store;
        private final LlmReadiness llm;
        public HkDiagnose(@Inject AnalyseGraph graph, @Inject DiagnosisStoreV2 store, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            var result = AnalysisDiagnosisSupport.runDiagnosis(graph, ctx, Market.HK);
            store.save(result, Market.HK);
            ctx.sendJson(200, result);
        }
    }
}
