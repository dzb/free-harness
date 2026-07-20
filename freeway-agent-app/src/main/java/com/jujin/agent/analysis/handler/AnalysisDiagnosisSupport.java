package com.jujin.agent.analysis.handler;

import com.jujin.agent.analyst.AnalyseGraph;
import com.jujin.agent.analyst.DiagnosisEvent;
import com.jujin.agent.analyst.DiagnosisResult;
import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.sse.SseEmitter;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.jujin.agent.analysis.handler.AnalysisSerialization.Serialize.decode;
import static com.jujin.agent.analysis.handler.AnalysisSerialization.Serialize.eventMap;
import static com.jujin.agent.data.DataUtils.pathVar;
import static com.jujin.agent.data.DataUtils.queryParam;

final class AnalysisDiagnosisSupport {

    private AnalysisDiagnosisSupport() {}

    static DiagnosisResult streamDiagnosis(AnalyseGraph graph, HttpContext ctx, Market market, SseEmitter emitter) {
        String mode = queryParam(ctx, "mode");
        String investStyle = queryParam(ctx, "investStyle");
        var heartbeat = Executors.newSingleThreadScheduledExecutor();
        heartbeat.scheduleAtFixedRate(() -> {
            synchronized (emitter) {
                try { emitter.send(": heartbeat\n\n"); } catch (Exception ignored) { heartbeat.shutdown(); }
            }
        }, 15, 15, TimeUnit.SECONDS);
        DiagnosisEvent.Listener listener = event -> {
            synchronized (emitter) {
                try { emitter.send(JsonUtils.stringify(eventMap(event))); } catch (Exception ignored) {}
            }
        };
        String pathVar = market == Market.US ? "ticker" : "code";
        String ticker = decode(pathVar(ctx, pathVar));
        DiagnosisResult result;
        if ("light".equals(mode)) result = graph.diagnoseLight(ticker, market, listener, investStyle);
        else result = graph.diagnose(ticker, market, listener, investStyle);
        heartbeat.shutdown();
        return result;
    }

    static DiagnosisResult runDiagnosis(AnalyseGraph graph, HttpContext ctx, Market market) {
        String pathVar = market == Market.US ? "ticker" : "code";
        String ticker = decode(pathVar(ctx, pathVar));
        String mode = queryParam(ctx, "mode");
        String investStyle = queryParam(ctx, "investStyle");
        return "light".equals(mode) ? graph.diagnoseLight(ticker, market, null, investStyle)
            : graph.diagnose(ticker, market, null, investStyle);
    }
}
