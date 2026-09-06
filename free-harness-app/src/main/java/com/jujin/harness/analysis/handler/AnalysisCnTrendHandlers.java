package com.jujin.harness.analysis.handler;

import com.jujin.harness.analyst.AnalyseGraph;
import com.jujin.harness.analyst.DiagnosisResult;
import com.jujin.harness.analyst.memory.DiagnosisMemory;
import com.jujin.harness.data.DataUtils;
import com.jujin.harness.data.Market;
import com.jujin.harness.analyst.LlmReadiness;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.Map;
import static com.jujin.harness.data.DataUtils.pathVar;
import static com.jujin.harness.data.DataUtils.queryParam;


/**
 * CN trend route.
 */
public final class AnalysisCnTrendHandlers {

    private AnalysisCnTrendHandlers() {}

    public static final class Trend implements RouteHandler {
        private final AnalyseGraph graph;
        private final DiagnosisMemory memory;
        private final LlmReadiness llm;
        public Trend(@Inject AnalyseGraph graph, @Inject DiagnosisMemory memory, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.graph = graph; this.memory = memory;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            String code = AnalysisSerialization.Serialize.decode(pathVar(ctx, "code"));
            Market market = Market.detect(code);
            String investStyle = queryParam(ctx, "investStyle");
            var result = graph.diagnose(code, market, null, investStyle);
            String prevCtx = memory.getPastContextForPrompt(code);  // TODO: pass investStyle after memory update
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
