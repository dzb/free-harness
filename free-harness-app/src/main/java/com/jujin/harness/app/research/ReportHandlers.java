package com.jujin.harness.app.research;

import static com.jujin.harness.market.DataUtils.pathVar;

import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

/** 研究报告的下载面：列表 + 按 id 取 Markdown。 */
public final class ReportHandlers {

    private ReportHandlers() {}

    public static final class ListReports implements RouteHandler {
        private final ReportStore reports;
        public ListReports(@Inject ReportStore reports) { this.reports = reports; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, Map.of("reports", reports.list(50)));
        }
    }

    public static final class GetReport implements RouteHandler {
        private final ReportStore reports;
        public GetReport(@Inject ReportStore reports) { this.reports = reports; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String id = pathVar(ctx, "name");
            var f = reports.resolve(id);
            if (f.isEmpty()) {
                ctx.sendJson(404, Map.of("error", "report not found"));
                return;
            }
            ctx.setHeader("Content-Type", "text/markdown; charset=utf-8");
            ctx.setHeader("Content-Disposition", "inline; filename=\"" + id + ".md\"");
            ctx.sendText(200, Files.readString(f.get(), StandardCharsets.UTF_8));
        }
    }
}
