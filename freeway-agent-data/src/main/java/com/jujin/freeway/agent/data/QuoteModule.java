package com.jujin.freeway.agent.data;

import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.*;

import java.io.IOException;
import java.util.*;

public final class QuoteModule implements Module2 {

    @Override
    public void bind(Binder b) {
        b.bind(MootdxClient.class).to(MootdxClient.class);
        b.bind(TencentQuoteClient.class).to(TencentQuoteClient.class);
        b.bind(QuoteService.class).to(QuoteServiceImpl.class);

        // Capture the singleton services at bind-time for route handlers
        var service = new QuoteServiceImpl(new TencentQuoteClient(), new MootdxClient());

        // REST endpoints
        b.contribute(Route.class)
            .add(Route.get("/api/quote/:code", ctx -> {
                StockQuote q = service.snapshot(ctx.pathVar("code"));
                ctx.sendJson(200, q);
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/quotes/batch", ctx -> {
                String raw = ctx.queryParam("codes");
                if (raw == null || raw.isBlank()) {
                    ctx.sendJson(400, Map.of("error", "codes query parameter required"));
                    return;
                }
                ctx.sendJson(200, service.snapshotBatch(Arrays.asList(raw.split(","))));
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/quote/:code/kline", ctx -> {
                String code = ctx.pathVar("code");
                String p = ctx.queryParam("period");
                var period = "w".equals(p) ? MootdxClient.Period.WEEKLY
                    : "m".equals(p) ? MootdxClient.Period.MONTHLY
                    : MootdxClient.Period.DAILY;
                int count = intParam(ctx, "count", 60);
                ctx.sendJson(200, service.kline(code, period, count));
            }));

        // Warmup
        b.contribute(RuntimeHook.class).add("quote.warmup", new RuntimeHook() {
            @Override
            public void start(Container c) {
                try { c.get(MootdxClient.class).kline("600519", MootdxClient.Period.DAILY, 1); }
                catch (IOException ignored) {}
            }
        });
    }

    private static int intParam(HttpContext ctx, String name, int def) {
        String v = ctx.queryParam(name);
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return def; }
    }
}
