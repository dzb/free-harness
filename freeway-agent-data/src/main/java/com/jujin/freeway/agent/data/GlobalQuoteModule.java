package com.jujin.freeway.agent.data;

import com.jujin.freeway.agent.data.db.KLineRepository;
import com.jujin.freeway.agent.data.indicator.IndicatorCalc;
import com.jujin.freeway.agent.data.indicator.IndicatorCalc.KdjPoint;
import com.jujin.freeway.agent.data.indicator.IndicatorCalc.MacdPoint;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Module2;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Module providing US stock and HK stock market data endpoints.
 * Binds quote clients, K-line clients, and REST routes for global markets.
 */
public final class GlobalQuoteModule implements Module2 {

    private static final Set<String> US_WATCHLIST = Set.of(
        "AAPL", "TSLA", "MSFT", "GOOGL", "NVDA", "META", "AMZN", "BABA", "NIO", "JD"
    );
    private static final Set<String> HK_WATCHLIST = Set.of(
        "00700", "09988", "00388", "00941", "01810", "02318", "09618", "02015", "09888", "09626"
    );

    @Override
    public void bind(Binder b) {
        // ── Clients ────────────────────────────────────────────
        b.bind(UsQuoteClient.class).to(UsQuoteClient.class);
        b.bind(HkQuoteClient.class).to(HkQuoteClient.class);
        b.bind(UsKLineClient.class).to(UsKLineClient.class);
        b.bind(HkKLineClient.class).to(HkKLineClient.class);

        // Capture for route handlers
        var usQuote = new UsQuoteClient();
        var hkQuote = new HkQuoteClient();
        var usKLine = new UsKLineClient();
        var hkKLine = new HkKLineClient();

        // ── US Routes ──────────────────────────────────────────
        // Single quote
        b.contribute(Route.class)
            .add(Route.get("/api/us/quote/{ticker}", ctx -> {
                try {
                    var q = usQuote.fetch(ctx.pathVar("ticker"));
                    if (q == null) { ctx.sendJson(404, Map.of("error", "not found")); return; }
                    ctx.sendJson(200, toMap(q));
                } catch (Exception e) { ctx.sendJson(500, Map.of("error", e.getMessage())); }
            }));

        // Batch quotes
        b.contribute(Route.class)
            .add(Route.get("/api/us/quotes/batch", ctx -> {
                String raw = ctx.queryParam("tickers");
                if (raw == null || raw.isBlank()) {
                    ctx.sendJson(400, Map.of("error", "tickers required")); return;
                }
                try {
                    var quotes = usQuote.fetchBatch(Arrays.asList(raw.split(",")));
                    ctx.sendJson(200, quotes.values().stream().map(GlobalQuoteModule::toMap).toList());
                } catch (Exception e) { ctx.sendJson(500, Map.of("error", e.getMessage())); }
            }));

        // Quick batch for watchlist
        b.contribute(Route.class)
            .add(Route.get("/api/us/watchlist", ctx -> {
                try {
                    var quotes = usQuote.fetchBatch(new ArrayList<>(US_WATCHLIST));
                    ctx.sendJson(200, quotes.values().stream().map(GlobalQuoteModule::toMap).toList());
                } catch (Exception e) { ctx.sendJson(500, Map.of("error", e.getMessage())); }
            }));

        // K-line
        b.contribute(Route.class)
            .add(Route.get("/api/us/kline/{ticker}", ctx -> {
                try {
                    int num = intParam(ctx, "num", 120);
                    var bars = usKLine.fetch(ctx.pathVar("ticker"), num);
                    ctx.sendJson(200, bars.stream().map(bar -> Map.of(
                        "date", bar.date().toString(),
                        "open", bar.open(), "high", bar.high(), "low", bar.low(),
                        "close", bar.close(), "volume", bar.volume()
                    )).toList());
                } catch (Exception e) { ctx.sendJson(500, Map.of("error", e.getMessage())); }
            }));

        // ── HK Routes ──────────────────────────────────────────
        b.contribute(Route.class)
            .add(Route.get("/api/hk/quote/{code}", ctx -> {
                try {
                    var q = hkQuote.fetch(ctx.pathVar("code"));
                    if (q == null) { ctx.sendJson(404, Map.of("error", "not found")); return; }
                    ctx.sendJson(200, toMap(q));
                } catch (Exception e) { ctx.sendJson(500, Map.of("error", e.getMessage())); }
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/hk/quotes/batch", ctx -> {
                String raw = ctx.queryParam("codes");
                if (raw == null || raw.isBlank()) {
                    ctx.sendJson(400, Map.of("error", "codes required")); return;
                }
                try {
                    var quotes = hkQuote.fetchBatch(Arrays.asList(raw.split(",")));
                    ctx.sendJson(200, quotes.values().stream().map(GlobalQuoteModule::toMap).toList());
                } catch (Exception e) { ctx.sendJson(500, Map.of("error", e.getMessage())); }
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/hk/watchlist", ctx -> {
                try {
                    var quotes = hkQuote.fetchBatch(new ArrayList<>(HK_WATCHLIST));
                    ctx.sendJson(200, quotes.values().stream().map(GlobalQuoteModule::toMap).toList());
                } catch (Exception e) { ctx.sendJson(500, Map.of("error", e.getMessage())); }
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/hk/kline/{code}", ctx -> {
                try {
                    String range = ctx.queryParam("range") != null ? ctx.queryParam("range") : "6mo";
                    var bars = hkKLine.fetchHk(ctx.pathVar("code"), range);
                    ctx.sendJson(200, bars.stream().map(bar -> Map.of(
                        "date", bar.date().toString(),
                        "open", bar.open(), "high", bar.high(), "low", bar.low(),
                        "close", bar.close(), "volume", bar.volume()
                    )).toList());
                } catch (Exception e) { ctx.sendJson(500, Map.of("error", e.getMessage())); }
            }));

        // ── Indicators (works with any market's K-line data) ───
        b.contribute(Route.class)
            .add(Route.get("/api/us/indicator/{ticker}/{name}", ctx -> {
                try {
                    int num = intParam(ctx, "num", 120);
                    var bars = usKLine.fetch(ctx.pathVar("ticker"), num);
                    ctx.sendJson(200, computeIndicator(ctx.pathVar("name"), bars));
                } catch (Exception e) { ctx.sendJson(500, Map.of("error", e.getMessage())); }
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/hk/indicator/{code}/{name}", ctx -> {
                try {
                    String range = ctx.queryParam("range") != null ? ctx.queryParam("range") : "6mo";
                    var bars = hkKLine.fetchHk(ctx.pathVar("code"), range);
                    ctx.sendJson(200, computeIndicator(ctx.pathVar("name"), bars));
                } catch (Exception e) { ctx.sendJson(500, Map.of("error", e.getMessage())); }
            }));
    }

    // ── Serialize GlobalQuote to a JSON-friendly map ──────────
    static Map<String, Object> toMap(GlobalQuote q) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", q.code());
        m.put("name", q.name());
        m.put("market", q.market().name());
        if (q.curPrice() != null) m.put("curPrice", q.curPrice());
        if (q.lastClose() != null) m.put("lastClose", q.lastClose());
        if (q.open() != null) m.put("open", q.open());
        if (q.high() != null) m.put("high", q.high());
        if (q.low() != null) m.put("low", q.low());
        if (q.volume() > 0) m.put("volume", q.volume());
        if (q.amount() != null) m.put("amount", q.amount());
        if (q.pe() != null) m.put("pe", q.pe());
        if (q.pb() != null) m.put("pb", q.pb());
        if (q.marketCap() != null) m.put("marketCap", q.marketCap());
        if (q.eps() != null) m.put("eps", q.eps());
        if (q.high52w() != null) m.put("high52w", q.high52w());
        if (q.low52w() != null) m.put("low52w", q.low52w());
        if (q.changePct() != null) m.put("changePct", q.changePct());
        var computed = q.changePctComputed();
        if (computed != null) m.put("changePct", computed);
        if (q.source() != null) m.put("source", q.source());
        return m;
    }

    // ── Compute technical indicators ──────────────────────────

    @SuppressWarnings("unchecked")
    private static Map<String, Object> computeIndicator(String name, List<?> bars) {
        var closes = new ArrayList<BigDecimal>();
        var highs = new ArrayList<BigDecimal>();
        var lows = new ArrayList<BigDecimal>();
        var dates = new ArrayList<String>();

        for (var bar : bars) {
            if (bar instanceof UsKLineClient.KLineBar b) {
                dates.add(b.date().toString());
                closes.add(b.close()); highs.add(b.high()); lows.add(b.low());
            } else if (bar instanceof HkKLineClient.KLineBar b) {
                dates.add(b.date().toString());
                closes.add(b.close()); highs.add(b.high()); lows.add(b.low());
            }
        }
        if (closes.isEmpty()) return Map.of("error", "no data");

        return switch (name.toLowerCase()) {
            case "macd" -> {
                var pts = IndicatorCalc.macd(closes);
                yield Map.of("indicator", "MACD(12,26,9)", "data",
                    pts.stream().map(p -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("date", dates.get(p.index()));
                        row.put("dif", p.dif()); row.put("dea", p.dea());
                        row.put("macdHist", p.macdHist());
                        return row;
                    }).toList());
            }
            case "rsi" -> {
                var vals = IndicatorCalc.rsi(closes, 14);
                yield Map.of("indicator", "RSI(14)", "data",
                    zipDates(dates, vals, "rsi"));
            }
            case "kdj" -> {
                var pts = IndicatorCalc.kdj(highs, lows, closes);
                yield Map.of("indicator", "KDJ(9,3,3)", "data",
                    pts.stream().map(p -> {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("date", dates.get(p.index()));
                        row.put("k", p.k()); row.put("d", p.d());
                        row.put("j", p.j());
                        return row;
                    }).toList());
            }
            case "boll" -> {
                var pts = IndicatorCalc.bollinger(closes);
                List<Map<String, Object>> bollData = new ArrayList<>();
                for (int i = 0; i < pts.size(); i++) {
                    var p = pts.get(i);
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("date", dates.get(i));
                    row.put("upper", p.upper()); row.put("middle", p.middle());
                    row.put("lower", p.lower()); row.put("bandwidth", p.bandwidth());
                    bollData.add(row);
                }
                yield Map.of("indicator", "BOLL(20,2)", "data", bollData);
            }
            case "ma" -> {
                var ma5 = IndicatorCalc.ma(closes, 5);
                var ma10 = IndicatorCalc.ma(closes, 10);
                var ma20 = IndicatorCalc.ma(closes, 20);
                var ma60 = IndicatorCalc.ma(closes, 60);
                yield Map.of("indicator", "MA(5,10,20,60)", "data",
                    zipMultiMa(dates, ma5, ma10, ma20, ma60));
            }
            default -> Map.of("error", "unknown indicator: " + name +
                " (use: macd, rsi, kdj, boll, ma)");
        };
    }

    private static List<Map<String, Object>> zipDates(List<String> dates,
            List<BigDecimal> vals, String label) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (int i = 0; i < dates.size(); i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", dates.get(i));
            row.put(label, vals.get(i));
            result.add(row);
        }
        return result;
    }

    private static List<Map<String, Object>> zipMultiMa(List<String> dates,
            List<BigDecimal> ma5, List<BigDecimal> ma10,
            List<BigDecimal> ma20, List<BigDecimal> ma60) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (int i = 0; i < dates.size(); i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("date", dates.get(i));
            row.put("ma5", ma5.get(i)); row.put("ma10", ma10.get(i));
            row.put("ma20", ma20.get(i)); row.put("ma60", ma60.get(i));
            result.add(row);
        }
        return result;
    }

    private static int intParam(HttpContext ctx, String name, int def) {
        String v = ctx.queryParam(name);
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return def; }
    }
}
