package com.jujin.agent.analysis.handler;

import com.jujin.agent.analyst.DiagnosisStoreV2;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;

import static com.jujin.agent.analysis.handler.AnalysisSerialization.Serialize.decode;
import static com.jujin.agent.data.DataUtils.pathVar;
import static com.jujin.agent.data.DataUtils.queryParam;

/**
 * History routes for diagnosis records.
 */
public final class AnalysisHistoryHandlers {

    private AnalysisHistoryHandlers() {}

    public static final class History implements RouteHandler {
        private final DiagnosisStoreV2 store;
        public History(@Inject DiagnosisStoreV2 store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            int limit = ctx.queryParam("limit").map(Integer::parseInt).orElse(10);
            ctx.sendJson(200, store.query(decode(pathVar(ctx, "code")), Math.min(limit, 50)));
        }
    }

    public static final class HistoryRange implements RouteHandler {
        private final DiagnosisStoreV2 store;
        public HistoryRange(@Inject DiagnosisStoreV2 store) { this.store = store; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String from = queryParam(ctx, "from"); String to = queryParam(ctx, "to");
            LocalDate f = from != null ? LocalDate.parse(from) : LocalDate.now().minusDays(7);
            LocalDate t = to != null ? LocalDate.parse(to) : LocalDate.now();
            ctx.sendJson(200, store.queryRange(f, t, 50));
        }
    }
}
