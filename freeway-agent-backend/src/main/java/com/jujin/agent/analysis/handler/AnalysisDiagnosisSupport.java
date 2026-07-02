package com.jujin.agent.analysis.handler;

import com.jujin.agent.analysis.AnalyseGraph;
import com.jujin.agent.analysis.DiagnosisEvent;
import com.jujin.agent.analysis.DiagnosisResult;
import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.sse.SseEmitter;

import static com.jujin.agent.analysis.handler.AnalysisHandlers.Serialize.decode;
import static com.jujin.agent.analysis.handler.AnalysisHandlers.Serialize.eventMap;
import static com.jujin.agent.data.DataUtils.pathVar;
import static com.jujin.agent.data.DataUtils.queryParam;

final class AnalysisDiagnosisSupport {

    private AnalysisDiagnosisSupport() {}

    static DiagnosisResult streamDiagnosis(AnalyseGraph graph, HttpContext ctx, Market market, SseEmitter emitter) {
        String mode = queryParam(ctx, "mode");
        DiagnosisEvent.Listener listener = event -> {
            synchronized (emitter) {
                try { emitter.send(JsonUtils.stringify(eventMap(event))); } catch (Exception ignored) {}
            }
        };
        String pathVar = market == Market.US ? "ticker" : "code";
        String ticker = decode(pathVar(ctx, pathVar));
        if ("light".equals(mode)) return graph.diagnoseLight(ticker, market, listener);
        return graph.diagnose(ticker, market, listener);
    }

    static DiagnosisResult runDiagnosis(AnalyseGraph graph, HttpContext ctx, Market market) {
        String pathVar = market == Market.US ? "ticker" : "code";
        String ticker = decode(pathVar(ctx, pathVar));
        String mode = queryParam(ctx, "mode");
        return "light".equals(mode) ? graph.diagnoseLight(ticker, market)
            : graph.diagnose(ticker, market);
    }
}
