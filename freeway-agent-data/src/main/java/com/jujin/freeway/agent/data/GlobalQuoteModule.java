package com.jujin.freeway.agent.data;

import static com.jujin.freeway.agent.data.DataUtils.intParam;

import com.jujin.freeway.agent.data.indicator.IndicatorCalc;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Module2;

import java.math.BigDecimal;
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
                ctx.sendJson(200, computeIndicator(ctx.pathVar("name"), toOhlcv(bars)));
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
                var bars = hkKLine.fetchHk(ctx.pathVar("code"), range);
                ctx.sendJson(200, toBarList(bars));
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/hk/indicator/{code}/{name}", ctx -> {
                String range = ctx.queryParam("range") != null ? ctx.queryParam("range") : "6mo";
                var bars = hkKLine.fetchHk(ctx.pathVar("code"), range);
                ctx.sendJson(200, computeIndicator(ctx.pathVar("name"), toOhlcv(bars)));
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

    private static List<Map<String, Object>> toBarList(List<?> bars) {
        return bars.stream().map(bar -> {
            try {
                var cls = bar.getClass();
                var m = new LinkedHashMap<String, Object>();
                m.put("date", cls.getMethod("date").invoke(bar).toString());
                m.put("open", cls.getMethod("open").invoke(bar));
                m.put("high", cls.getMethod("high").invoke(bar));
                m.put("low", cls.getMethod("low").invoke(bar));
                m.put("close", cls.getMethod("close").invoke(bar));
                m.put("volume", cls.getMethod("volume").invoke(bar));
                return m;
            } catch (Exception e) { return null; }
        }).filter(Objects::nonNull).map(m -> (Map<String, Object>) m).toList();
    }

    // ── Indicators ─────────────────────────────────────────

    private record Ohlcv(List<BigDecimal> closes, List<BigDecimal> highs,
                         List<BigDecimal> lows, List<String> dates) {}

    private static Ohlcv toOhlcv(List<?> bars) {
        var closes = new ArrayList<BigDecimal>();
        var highs = new ArrayList<BigDecimal>();
        var lows = new ArrayList<BigDecimal>();
        var dates = new ArrayList<String>();
        try {
            for (var bar : bars) {
                var cls = bar.getClass();
                dates.add(cls.getMethod("date").invoke(bar).toString());
                closes.add((BigDecimal) cls.getMethod("close").invoke(bar));
                highs.add((BigDecimal) cls.getMethod("high").invoke(bar));
                lows.add((BigDecimal) cls.getMethod("low").invoke(bar));
            }
        } catch (Exception ignored) {}
        return new Ohlcv(closes, highs, lows, dates);
    }

    private static Map<String, Object> computeIndicator(String name, Ohlcv d) {
        if (d.closes.isEmpty()) return Map.of("error", "no data");
        return switch (name.toLowerCase()) {
            case "macd" -> {
                var pts = IndicatorCalc.macd(d.closes);
                yield indicatorResult("MACD(12,26,9)",
                    pts.stream().map(p -> row("date", d.dates.get(p.index()),
                        "dif", p.dif(), "dea", p.dea(), "macdHist", p.macdHist())).toList());
            }
            case "rsi" -> indicatorResult("RSI(14)",
                zipDates(d.dates, IndicatorCalc.rsi(d.closes, 14), "rsi"));
            case "kdj" -> {
                var pts = IndicatorCalc.kdj(d.highs, d.lows, d.closes);
                yield indicatorResult("KDJ(9,3,3)",
                    pts.stream().map(p -> row("date", d.dates.get(p.index()),
                        "k", p.k(), "d", p.d(), "j", p.j())).toList());
            }
            case "boll" -> {
                var pts = IndicatorCalc.bollinger(d.closes);
                var list = new ArrayList<Map<String, Object>>();
                for (int i = 0; i < pts.size(); i++) {
                    var p = pts.get(i);
                    list.add(row("date", d.dates.get(i), "upper", p.upper(),
                        "middle", p.middle(), "lower", p.lower(), "bandwidth", p.bandwidth()));
                }
                yield indicatorResult("BOLL(20,2)", list);
            }
            case "ma" -> {
                var ma5 = IndicatorCalc.ma(d.closes, 5);
                var ma10 = IndicatorCalc.ma(d.closes, 10);
                var ma20 = IndicatorCalc.ma(d.closes, 20);
                var ma60 = IndicatorCalc.ma(d.closes, 60);
                var list = new ArrayList<Map<String, Object>>();
                for (int i = 0; i < d.dates.size(); i++) {
                    list.add(row("date", d.dates.get(i), "ma5", ma5.get(i),
                        "ma10", ma10.get(i), "ma20", ma20.get(i), "ma60", ma60.get(i)));
                }
                yield indicatorResult("MA(5,10,20,60)", list);
            }
            default -> Map.of("error", "unknown indicator: " + name + " (use: macd, rsi, kdj, boll, ma)");
        };
    }

    private static List<Map<String, Object>> zipDates(List<String> dates, List<BigDecimal> vals, String label) {
        var result = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < dates.size(); i++) {
            result.add(row("date", dates.get(i), label, vals.get(i)));
        }
        return result;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Map<String, Object> indicatorResult(String name, List data) {
        var m = new LinkedHashMap<String, Object>();
        m.put("indicator", name);
        m.put("data", data);
        return m;
    }

    /** Build a map from alternating key-value pairs. */
    private static Map<String, Object> row(Object... kv) {
        var m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length - 1; i += 2) {
            m.put(kv[i].toString(), kv[i + 1]);
        }
        return m;
    }
}
