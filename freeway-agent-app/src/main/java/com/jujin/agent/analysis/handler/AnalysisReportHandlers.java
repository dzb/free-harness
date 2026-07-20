package com.jujin.agent.analysis.handler;

import com.jujin.agent.analyst.AnalyseGraph;
import com.jujin.agent.analyst.ReportGenerator;
import com.jujin.agent.data.Market;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;

import static com.jujin.agent.data.DataUtils.pathVar;

/**
 * Report rendering route.
 */
public final class AnalysisReportHandlers {

    private AnalysisReportHandlers() {}

    public static final class Report implements RouteHandler {
        private final AnalyseGraph graph;
        public Report(@Inject AnalyseGraph graph) { this.graph = graph; }
        @Override public void handle(HttpContext ctx) throws Exception {
            ctx.sendJson(200, Map.of("html",
                ReportGenerator.toHtml(graph.diagnose(AnalysisSerialization.Serialize.decode(pathVar(ctx, "code")), Market.CN))));
        }
    }
}
