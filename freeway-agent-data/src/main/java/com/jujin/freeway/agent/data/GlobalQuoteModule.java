package com.jujin.freeway.agent.data;

import static com.jujin.freeway.agent.data.DataUtils.intParam;

import com.jujin.freeway.agent.data.indicator.IndicatorService;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Module2;

import java.util.*;

/**
 * US and HK market data endpoints — quotes, K-line, technical indicators.
 */
public final class GlobalQuoteModule implements Module2 {

    static final Set<String> US_WATCHLIST = Set.of(
        "AAPL", "TSLA", "MSFT", "GOOGL", "NVDA", "META", "AMZN", "BABA", "NIO", "JD"
    );
    static final Set<String> HK_WATCHLIST = Set.of(
        "00700", "09988", "00388", "00941", "01810", "02318", "09618", "02015", "09888", "09626"
    );

    @Override
    public void bind(Binder b) {
        var usQuote = new UsQuoteClient();
        var hkQuote = new HkQuoteClient();
        var usKLine = new UsKLineClient();
        var hkKLine = new HkKLineClient();
        var watchlistStore = new WatchlistStore(
            java.nio.file.Path.of(System.getProperty("user.home"), ".freeway-agent"));

        // ── Watchlist management ──────────────────────────
        b.contribute(Route.class)
            .add(Route.get("/api/watchlist/{market}", ctx -> {
                Market m = Market.valueOf(ctx.pathVar("market").toUpperCase());
                ctx.sendJson(200, Map.of("market", m.name(), "stocks", watchlistStore.load(m)));
            }));
        b.contribute(Route.class)
            .add(Route.post("/api/watchlist/{market}", ctx -> {
                Market m = Market.valueOf(ctx.pathVar("market").toUpperCase());
                String raw = ctx.queryParam("stocks");
                if (raw == null || raw.isBlank()) {
                    ctx.sendJson(400, Map.of("error", "stocks required")); return;
                }
                Set<String> stocks = new LinkedHashSet<>(Arrays.asList(raw.split(",")));
                watchlistStore.save(m, stocks);
                ctx.sendJson(200, Map.of("saved", stocks.size()));
            }));

        // ═══════════════════════════════════════════════════════
        // US Routes
        // ═══════════════════════════════════════════════════════

        b.contribute(Route.class)
            .add(Route.get("/api/us/quote/{ticker}", ctx -> {
                var q = usQuote.fetch(ctx.pathVar("ticker"));
                if (q == null) { ctx.sendJson(404, Map.of("error", "not found")); return; }
                ctx.sendJson(200, toMap(q));
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/us/quotes/batch", ctx -> {
                String raw = ctx.queryParam("codes");
                if (raw == null || raw.isBlank()) {
                    ctx.sendJson(400, Map.of("error", "codes required")); return;
                }
                var quotes = usQuote.fetchBatch(Arrays.asList(raw.split(",")));
                ctx.sendJson(200, quotes.values().stream().map(GlobalQuoteModule::toMap).toList());
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/us/watchlist", ctx -> {
                var quotes = usQuote.fetchBatch(new ArrayList<>(US_WATCHLIST));
                ctx.sendJson(200, quotes.values().stream().map(GlobalQuoteModule::toMap).toList());
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/us/kline/{ticker}", ctx -> {
                int num = intParam(ctx, "num", 120);
                var bars = usKLine.fetch(ctx.pathVar("ticker"), num);
                ctx.sendJson(200, toBarList(bars));
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/us/indicator/{ticker}/{name}", ctx -> {
                int num = intParam(ctx, "num", 120);
                var bars = usKLine.fetch(ctx.pathVar("ticker"), num);
                ctx.sendJson(200, IndicatorService.compute(ctx.pathVar("name"), (List) bars));
            }));

        // ═══════════════════════════════════════════════════════
        // HK Routes
        // ═══════════════════════════════════════════════════════

        b.contribute(Route.class)
            .add(Route.get("/api/hk/quote/{code}", ctx -> {
                var q = hkQuote.fetch(ctx.pathVar("code"));
                if (q == null) { ctx.sendJson(404, Map.of("error", "not found")); return; }
                ctx.sendJson(200, toMap(q));
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/hk/quotes/batch", ctx -> {
                String raw = ctx.queryParam("codes");
                if (raw == null || raw.isBlank()) {
                    ctx.sendJson(400, Map.of("error", "codes required")); return;
                }
                var quotes = hkQuote.fetchBatch(Arrays.asList(raw.split(",")));
                ctx.sendJson(200, quotes.values().stream().map(GlobalQuoteModule::toMap).toList());
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/hk/watchlist", ctx -> {
                var quotes = hkQuote.fetchBatch(new ArrayList<>(HK_WATCHLIST));
                ctx.sendJson(200, quotes.values().stream().map(GlobalQuoteModule::toMap).toList());
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/hk/kline/{code}", ctx -> {
                String range = ctx.queryParam("range") != null ? ctx.queryParam("range") : "6mo";
                try {
                    var bars = hkKLine.fetchHk(ctx.pathVar("code"), range);
                    ctx.sendJson(200, toBarList(bars));
                } catch (Exception e) {
                    ctx.sendJson(200, List.of()); // empty array on failure
                }
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/hk/indicator/{code}/{name}", ctx -> {
                String range = ctx.queryParam("range") != null ? ctx.queryParam("range") : "6mo";
                var bars = hkKLine.fetchHk(ctx.pathVar("code"), range);
                ctx.sendJson(200, IndicatorService.compute(ctx.pathVar("name"), (List) bars));
            }));
    }

    // ── Serialization ──────────────────────────────────────

    static Map<String, Object> toMap(GlobalQuote q) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", q.code()); m.put("name", q.name()); m.put("market", q.market().name());
        putIf(m, "curPrice", q.curPrice()); putIf(m, "lastClose", q.lastClose());
        putIf(m, "open", q.open()); putIf(m, "high", q.high()); putIf(m, "low", q.low());
        if (q.volume() > 0) m.put("volume", q.volume());
        putIf(m, "amount", q.amount()); putIf(m, "pe", q.pe()); putIf(m, "pb", q.pb());
        putIf(m, "marketCap", q.marketCap()); putIf(m, "eps", q.eps());
        putIf(m, "high52w", q.high52w()); putIf(m, "low52w", q.low52w());
        putIf(m, "changePct", q.changePctComputed());
        if (q.source() != null) m.put("source", q.source());
        return m;
    }
    private static void putIf(Map<String, Object> m, String k, Object v) {
        if (v != null) m.put(k, v);
    }

    private static List<Map<String, Object>> toBarList(List<? extends KLineBar> bars) {
        return bars.stream().map(bar -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("date", bar.date().toString());
            m.put("open", bar.open()); m.put("high", bar.high());
            m.put("low", bar.low()); m.put("close", bar.close());
            m.put("volume", bar.volume());
            return m;
        }).map(m -> (Map<String, Object>) m).toList();
    }

}
