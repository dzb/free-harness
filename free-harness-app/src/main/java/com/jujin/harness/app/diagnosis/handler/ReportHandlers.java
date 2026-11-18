package com.jujin.harness.app.diagnosis.handler;
import static com.jujin.harness.app.web.ResponseMapper.decode;
import com.jujin.harness.app.web.HandlerSupport;
import com.jujin.harness.app.web.ResponseMapper;
import static com.jujin.harness.market.DataUtils.pathVar;

import com.jujin.harness.diagnosis.DiagnosisGraph;
import com.jujin.harness.diagnosis.report.ReportGenerator;
import com.jujin.harness.market.Market;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;


/**
 * Report rendering route.
 */
public final class ReportHandlers {

    private ReportHandlers() {}

    public static final class Report implements RouteHandler {
        private final DiagnosisGraph graph;
        private final LlmReadiness llm;
        public Report(@Inject DiagnosisGraph graph, @Inject LlmReadiness llm) { this.llm = llm; this.graph = graph; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            ctx.sendJson(200, Map.of("html",
                ReportGenerator.toHtml(graph.diagnose(ResponseMapper.decode(pathVar(ctx, "code")), Market.CN))));
        }
    }
}
