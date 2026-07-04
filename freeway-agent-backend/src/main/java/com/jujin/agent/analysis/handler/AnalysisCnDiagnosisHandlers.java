package com.jujin.agent.analysis.handler;

import com.jujin.agent.analysis.*;
import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.jujin.agent.data.DataUtils.pathVar;
import static com.jujin.agent.data.DataUtils.queryParam;

/**
 * CN diagnosis routes.
 */
public final class AnalysisCnDiagnosisHandlers {

    private AnalysisCnDiagnosisHandlers() {}

    public static final class Diagnose implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStore store;
        public Diagnose(@Inject AnalyseGraph graph, @Inject DiagnosisStore store) {
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            String mode = queryParam(ctx, "mode");
            String code = AnalysisHandlers.Serialize.decode(pathVar(ctx, "code"));
            String investStyle = queryParam(ctx, "investStyle");
            var result = "light".equals(mode) ? graph.diagnoseLight(code, Market.CN, null, investStyle)
                : graph.diagnose(code, Market.CN, null, investStyle);
            store.save(result, Market.CN);
            ctx.sendJson(200, result);
        }
    }

    public static final class DiagnoseStream implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisStore store;
        public DiagnoseStream(@Inject AnalyseGraph graph, @Inject DiagnosisStore store) {
            this.graph = graph; this.store = store;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            try (SseEmitter emitter = ctx.sse()) {
                String mode = queryParam(ctx, "mode");
                String investStyle = queryParam(ctx, "investStyle");
                String code = AnalysisHandlers.Serialize.decode(pathVar(ctx, "code"));
                // Keep-alive heartbeat — prevents browser timeout during long LLM calls
                var heartbeat = Executors.newSingleThreadScheduledExecutor();
                heartbeat.scheduleAtFixedRate(() -> {
                    synchronized (emitter) {
                        try { emitter.send(": heartbeat\n\n"); } catch (Exception ignored) { heartbeat.shutdown(); }
                    }
                }, 15, 15, TimeUnit.SECONDS);
                DiagnosisEvent.Listener listener = event -> {
                    synchronized (emitter) {
                        try { emitter.send(JsonUtils.stringify(AnalysisHandlers.Serialize.eventMap(event))); } catch (Exception ignored) {}
                    }
                };
                DiagnosisResult result;
                if ("light".equals(mode)) result = graph.diagnoseLight(code, Market.CN, listener, investStyle);
                else result = graph.diagnose(code, Market.CN, listener, investStyle);
                store.save(result, Market.CN);
                heartbeat.shutdown();
            }
        }
    }
}
