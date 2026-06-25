package com.jujin.freeway.agent.data;

import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.util.*;

/** Route handler that bridges HTTP requests to QuoteService. */
final class QuoteController {

    @Inject private QuoteService quoteService;

    void snapshot(HttpContext ctx) throws IOException, InterruptedException {
        StockQuote q = quoteService.snapshot(ctx.pathVar("code"));
        ctx.sendJson(200, q);
    }

    void snapshotBatch(HttpContext ctx) throws IOException, InterruptedException {
        String raw = ctx.queryParam("codes");
        if (raw == null || raw.isBlank()) {
            ctx.sendJson(400, Map.of("error", "codes query parameter required"));
            return;
        }
        Map<String, StockQuote> results = quoteService.snapshotBatch(Arrays.asList(raw.split(",")));
        ctx.sendJson(200, results);
    }

    void kline(HttpContext ctx) throws IOException, InterruptedException {
        String code = ctx.pathVar("code");
        String p = ctx.queryParam("period");
        MootdxClient.Period period = "w".equals(p) ? MootdxClient.Period.WEEKLY
            : "m".equals(p) ? MootdxClient.Period.MONTHLY
            : MootdxClient.Period.DAILY;
        int count = intParam(ctx, "count", 60);
        ctx.sendJson(200, quoteService.kline(code, period, count));
    }

    private static int intParam(HttpContext ctx, String name, int def) {
        String v = ctx.queryParam(name);
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return def; }
    }
}
