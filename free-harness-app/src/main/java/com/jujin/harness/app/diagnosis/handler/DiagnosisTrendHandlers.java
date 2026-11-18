package com.jujin.harness.app.diagnosis.handler;
import static com.jujin.harness.app.web.ResponseMapper.decode;
import com.jujin.harness.app.web.HandlerSupport;
import com.jujin.harness.app.web.ResponseMapper;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.harness.diagnosis.DiagnosisGraph;
import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.market.Market;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.Map;

/**
 * CN trend route.
 */
public final class DiagnosisTrendHandlers {

    private DiagnosisTrendHandlers() {}

    public static final class Trend implements RouteHandler {
        private final DiagnosisGraph graph;
        private final DiagnosisMemory memory;
        private final LlmReadiness llm;
        public Trend(@Inject DiagnosisGraph graph, @Inject DiagnosisMemory memory, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.graph = graph; this.memory = memory;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            String code = ResponseMapper.decode(pathVar(ctx, "code"));
            Market market = Market.detect(code);
            String investStyle = queryParam(ctx, "investStyle");
            var result = graph.diagnose(code, market, null, investStyle);
            String prevCtx = memory.getPastContextForPrompt(code, investStyle);
            boolean hasPrev = !prevCtx.isBlank();
            String trend = "首次诊股";
            if (hasPrev) {
                var prevDec = prevCtx.contains("BUY") || prevCtx.contains("OVERWEIGHT") ? "bullish"
                    : prevCtx.contains("SELL") || prevCtx.contains("UNDERWEIGHT") ? "bearish" : "neutral";
                var curDec = result.decision() == DiagnosisResult.Decision.BUY
                    || result.decision() == DiagnosisResult.Decision.OVERWEIGHT ? "bullish"
                    : result.decision() == DiagnosisResult.Decision.SELL
                    || result.decision() == DiagnosisResult.Decision.UNDERWEIGHT ? "bearish" : "neutral";
                trend = prevDec.equals(curDec) ? "维持" + prevDec : prevDec + "→" + curDec;
            }
            ctx.sendJson(200, Map.of("code", code, "decision", result.decision().name(),
                "confidence", result.confidence(), "position", result.position(),
                "trend", trend, "hasPrevious", hasPrev));
        }
    }
}
