package com.jujin.harness.analysis.handler;

import com.jujin.harness.diagnosis.AnalyseGraph;
import com.jujin.harness.diagnosis.prompt.ReportGenerator;
import com.jujin.harness.market.Market;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

import static com.jujin.harness.market.DataUtils.pathVar;

/**
 * Report rendering route.
 */
public final class AnalysisReportHandlers {

    private AnalysisReportHandlers() {}

    public static final class Report implements RouteHandler {
        private final AnalyseGraph graph;
        private final LlmReadiness llm;
        public Report(@Inject AnalyseGraph graph, @Inject LlmReadiness llm) { this.llm = llm; this.graph = graph; }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            ctx.sendJson(200, Map.of("html",
                ReportGenerator.toHtml(graph.diagnose(AnalysisSerialization.Serialize.decode(pathVar(ctx, "code")), Market.CN))));
        }
    }
}
