package com.jujin.harness.analysis.handler;

import com.jujin.harness.analyst.AnalyseGraph;
import com.jujin.harness.analyst.ClientGoneException;
import com.jujin.harness.analyst.DiagnosisEvent;
import com.jujin.harness.analyst.DiagnosisResult;
import com.jujin.harness.data.Market;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.sse.SseEmitter;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.jujin.harness.analysis.handler.AnalysisSerialization.Serialize.decode;
import static com.jujin.harness.analysis.handler.AnalysisSerialization.Serialize.eventMap;
import static com.jujin.harness.data.DataUtils.pathVar;
import static com.jujin.harness.data.DataUtils.queryParam;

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
                try { emitter.send(JsonUtils.stringify(eventMap(event))); }
                catch (Exception disconnected) {
                    throw new ClientGoneException(disconnected);   // 断连即中止 runGraph（审计 F-27）
                }
            }
        };
        String pathVar = market == Market.US ? "ticker" : "code";
        String ticker = decode(pathVar(ctx, pathVar));
        DiagnosisResult result;
        try {
            if ("light".equals(mode)) return graph.diagnoseLight(ticker, market, listener, investStyle);
            else return graph.diagnose(ticker, market, listener, investStyle);
        } finally {
            heartbeat.shutdown();
        }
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
