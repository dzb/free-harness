package com.jujin.agent.data.indicator;

import com.jujin.agent.data.KLineBar;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bridges K-line data to technical indicator computation and JSON-serializable output.
 * Pure computation — no I/O, no state.
 */
public final class IndicatorService {

    private IndicatorService() {}

    /** Compute a named indicator from K-line bars. */
    public static Map<String, Object> compute(String name, List<? extends KLineBar> bars) {
        var d = toOhlcv(bars);
        if (d.closes.isEmpty()) return Map.of("error", "no data");
        return switch (name.toLowerCase()) {
            case "macd" -> {
                var pts = IndicatorCalc.macd(d.closes);
                yield result("MACD(12,26,9)",
                    pts.stream().map(p -> row("date", d.dates.get(p.index()),
                        "dif", p.dif(), "dea", p.dea(), "macdHist", p.macdHist())).toList());
            }
            case "rsi" -> result("RSI(14)",
                zipDates(d.dates, IndicatorCalc.rsi(d.closes, 14), "rsi"));
            case "kdj" -> {
                var pts = IndicatorCalc.kdj(d.highs, d.lows, d.closes);
                yield result("KDJ(9,3,3)",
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
                yield result("BOLL(20,2)", list);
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
                yield result("MA(5,10,20,60)", list);
            }
            default -> Map.of("error", "unknown indicator: " + name
                + " (use: macd, rsi, kdj, boll, ma)");
        };
    }

    // ── Internal helpers ──────────────────────────────────

    private record Ohlcv(List<BigDecimal> closes, List<BigDecimal> highs,
                         List<BigDecimal> lows, List<String> dates) {}

    private static Ohlcv toOhlcv(List<? extends KLineBar> bars) {
        var closes = new ArrayList<BigDecimal>();
        var highs = new ArrayList<BigDecimal>();
        var lows = new ArrayList<BigDecimal>();
        var dates = new ArrayList<String>();
        for (var bar : bars) {
            dates.add(bar.date().toString());
            closes.add(bar.close()); highs.add(bar.high()); lows.add(bar.low());
        }
        return new Ohlcv(closes, highs, lows, dates);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Map<String, Object> result(String name, List data) {
        var m = new LinkedHashMap<String, Object>();
        m.put("indicator", name); m.put("data", data);
        return m;
    }

    private static Map<String, Object> row(Object... kv) {
        var m = new LinkedHashMap<String, Object>();
        for (int i = 0; i < kv.length - 1; i += 2) m.put(kv[i].toString(), kv[i + 1]);
        return m;
    }

    private static List<Map<String, Object>> zipDates(List<String> dates,
            List<BigDecimal> vals, String label) {
        var result = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < dates.size(); i++) result.add(row("date", dates.get(i), label, vals.get(i)));
        return result;
    }
}
