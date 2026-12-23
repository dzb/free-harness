package com.jujin.harness.app.diagnosis.handler;
import com.jujin.harness.app.web.HandlerSupport;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.harness.app.diagnosis.DiagnosisRunService;
import com.jujin.harness.diagnosis.InvestStyleProfile;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.market.Market;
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
        private final DiagnosisRunService runs;
        private final LlmReadiness llm;
        public Compare(@Inject DiagnosisRunService runs, @Inject LlmReadiness llm) {
            this.llm = llm; this.runs = runs;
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
            String style = runs.defaultStyleId();
            for (String code : codes) {
                try {
                    String ticker = code.trim();
                    var outcome = runs.runFresh(new DiagnosisRunService.Request(
                        mkt, ticker, InvestStyleProfile.of(style), "full", null,
                        null, null, false));
                    var r = outcome.result();
                    if (r == null) {
                        results.add(Map.of("code", ticker, "error", "诊断未返回结果"));
                        continue;
                    }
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
