package com.jujin.agent.data.indicator;

import com.jujin.agent.data.KLineBar;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Pre-computed technical indicator summary for a single stock.
 *
 * <p>Feeds the market analyst with structured indicator readings so the
 * LLM interprets results rather than computing them from raw OHLCV.
 *
 * <p>All computation is pure Java — zero LLM calls.
 */
public record TechnicalSummary(
    // — Price context —
    BigDecimal latestClose,
    BigDecimal chg5d,           // 5-day change %
    BigDecimal chg20d,          // 20-day change %
    BigDecimal high60d,         // 60-day highest close
    BigDecimal low60d,          // 60-day lowest close
    BigDecimal high52w,         // 250-day highest close (≈52周)
    BigDecimal low52w,          // 250-day lowest close
    // — Moving averages —
    BigDecimal ma5, BigDecimal ma10, BigDecimal ma20,
    String maAlignment,         // "多头排列" | "空头排列" | "交叉"
    // — MACD —
    BigDecimal macdDif, BigDecimal macdDea, BigDecimal macdHist,
    String macdSignal,          // "金叉(N日前)" | "死叉(N日前)" | "持续"
    // — RSI —
    BigDecimal rsi14,
    String rsiZone,             // "超买" | "超卖" | "中性偏强" | "中性偏弱"
    // — KDJ —
    BigDecimal kdjK, BigDecimal kdjD, BigDecimal kdjJ,
    String kdjDirection,        // "向上发散" | "向下" | "收敛"
    // — Bollinger Bands —
    BigDecimal bollUpper, BigDecimal bollMiddle, BigDecimal bollLower,
    String bollPosition,        // "触及上轨" | "中轨上方" | "中轨下方" | "触及下轨"
    // — Volume —
    long latestVolume,
    long avgVolume20,           // 20-day average volume
    BigDecimal volRatio,        // latestVolume / avgVolume20
    // — Pattern detection —
    BigDecimal support,         // 20-day low (nearest support)
    BigDecimal resistance,      // 20-day high (nearest resistance)
    String volDivergence,       // 量价背离: "价升量缩(顶背离)" | "价跌量增(底背离)" | "无背离"
    // — Number of bars used —
    int barCount
) {

    /** Compute from a list of K-line bars. Bars must be sorted by date ascending. */
    public static TechnicalSummary compute(List<? extends KLineBar> bars) {
        if (bars == null || bars.size() < 20)
            return null;

        var closes = new ArrayList<BigDecimal>(bars.size());
        var highs = new ArrayList<BigDecimal>(bars.size());
        var lows = new ArrayList<BigDecimal>(bars.size());
        var volumes = new ArrayList<Long>(bars.size());

        for (var b : bars) {
            closes.add(b.close());
            highs.add(b.high());
            lows.add(b.low());
            volumes.add(b.volume());
        }

        int n = closes.size();
        BigDecimal latestClose = closes.get(n - 1);
        BigDecimal chg5d = pctChange(closes.get(n - 1),
            closes.get(Math.max(0, n - 6)));
        BigDecimal chg20d = pctChange(closes.get(n - 1),
            closes.get(Math.max(0, n - 21)));
        BigDecimal high60d = closes.subList(Math.max(0, n - 60), n).stream()
            .max(Comparator.naturalOrder()).orElse(latestClose);
        BigDecimal low60d = closes.subList(Math.max(0, n - 60), n).stream()
            .min(Comparator.naturalOrder()).orElse(latestClose);
        BigDecimal high52w = closes.subList(Math.max(0, n - 250), n).stream()
            .max(Comparator.naturalOrder()).orElse(high60d);
        BigDecimal low52w = closes.subList(Math.max(0, n - 250), n).stream()
            .min(Comparator.naturalOrder()).orElse(low60d);

        // MA
        var ma5List = IndicatorCalc.ma(closes, 5);
        var ma10List = IndicatorCalc.ma(closes, 10);
        var ma20List = IndicatorCalc.ma(closes, 20);
        BigDecimal ma5 = last(ma5List);
        BigDecimal ma10 = last(ma10List);
        BigDecimal ma20 = last(ma20List);
        String maAlign = maAlignment(ma5, ma10, ma20,
            lastBefore(ma5List, 1), lastBefore(ma10List, 1), lastBefore(ma20List, 1));

        // MACD
        var macdList = IndicatorCalc.macd(closes);
        var macd = last(macdList);
        BigDecimal macdDif = macd != null ? macd.dif() : BigDecimal.ZERO;
        BigDecimal macdDea = macd != null ? macd.dea() : BigDecimal.ZERO;
        BigDecimal macdHist = macd != null ? macd.macdHist() : BigDecimal.ZERO;
        String macdSig = macdSignal(macdList);

        // RSI
        var rsiList = IndicatorCalc.rsi(closes, 14);
        BigDecimal rsi14 = last(rsiList) != null ? last(rsiList).setScale(1, RoundingMode.HALF_UP) : null;
        String rsiZone = rsiZone(rsi14);

        // KDJ
        var kdjList = IndicatorCalc.kdj(highs, lows, closes);
        var kdj = last(kdjList);
        BigDecimal kdjK = kdj != null ? kdj.k() : null;
        BigDecimal kdjD = kdj != null ? kdj.d() : null;
        BigDecimal kdjJ = kdj != null ? kdj.j() : null;
        String kdjDir = kdjDirection(kdjList);

        // Bollinger
        var bollList = IndicatorCalc.bollinger(closes);
        var boll = last(bollList);
        BigDecimal bollUpper = boll != null ? boll.upper() : null;
        BigDecimal bollMiddle = boll != null ? boll.middle() : null;
        BigDecimal bollLower = boll != null ? boll.lower() : null;
        String bollPos = bollPosition(latestClose, bollUpper, bollMiddle, bollLower);

        // Volume
        long latestVolume = volumes.get(n - 1);
        long avgVolume20 = 0;
        for (int i = Math.max(0, n - 21); i < n; i++)
            avgVolume20 += volumes.get(i);
        avgVolume20 /= Math.min(n, 20);
        BigDecimal volRatio = avgVolume20 > 0
            ? new BigDecimal(latestVolume).divide(
                new BigDecimal(avgVolume20), 2, RoundingMode.HALF_UP)
            : BigDecimal.ONE;

        // Pattern: support/resistance (20-day swing lows/highs)
        BigDecimal support = null, resistance = null;
        if (n >= 5) {
            var sub20 = closes.subList(Math.max(0, n - 20), n);
            var subHighs = highs.subList(Math.max(0, n - 20), n);
            support = sub20.stream().min(Comparator.naturalOrder()).orElse(latestClose);
            resistance = subHighs.stream().max(Comparator.naturalOrder()).orElse(latestClose);
        }

        // Pattern: volume divergence — compare price trend vs volume trend over last 10 bars
        String volDiv = "无背离";
        if (n >= 10) {
            boolean priceUp = latestClose.compareTo(closes.get(n - 11)) > 0;
            long volNow = 0, volThen = 0;
            for (int i = n - 5; i < n; i++) volNow += volumes.get(i);
            for (int i = n - 10; i < n - 5; i++) volThen += volumes.get(i);
            if (priceUp && volNow < volThen) volDiv = "价升量缩(顶背离风险)";
            else if (!priceUp && volNow > volThen) volDiv = "价跌量增(底背离信号)";
        }

        return new TechnicalSummary(
            latestClose, chg5d, chg20d, high60d, low60d,
            high52w, low52w,
            ma5, ma10, ma20, maAlign,
            macdDif, macdDea, macdHist, macdSig,
            rsi14, rsiZone,
            kdjK, kdjD, kdjJ, kdjDir,
            bollUpper, bollMiddle, bollLower, bollPos,
            latestVolume, avgVolume20, volRatio,
            support != null ? support : BigDecimal.ZERO,
            resistance != null ? resistance : BigDecimal.ZERO,
            volDiv,
            n);
    }

    /** Format as prompt-ready Chinese text for the market analyst. */
    public String toPromptContext() {
        var sb = new StringBuilder();
        sb.append("=== 技术指标预计算 ===\n");
        sb.append("数据: ").append(barCount).append(" 根日K线\n\n");

        sb.append("【价格】\n");
        sb.append("最新收盘: ").append(latestClose).append("\n");
        sb.append("5日涨跌: ").append(fmtPct(chg5d)).append(" | 20日涨跌: ").append(fmtPct(chg20d)).append("\n");
        sb.append("60日最高: ").append(high60d).append(" | 60日最低: ").append(low60d).append("\n\n");

        sb.append("【均线】\n");
        sb.append("MA5: ").append(ma5).append(" | MA10: ").append(ma10)
            .append(" | MA20: ").append(ma20).append("\n");
        sb.append("排列: ").append(maAlignment).append("\n\n");

        sb.append("【MACD (12,26,9)】\n");
        sb.append("DIF: ").append(macdDif).append(" | DEA: ").append(macdDea)
            .append(" | 柱: ").append(macdHist).append("\n");
        sb.append("信号: ").append(macdSignal).append("\n\n");

        sb.append("【RSI (14)】\n");
        sb.append("值: ").append(rsi14).append(" → ").append(rsiZone).append("\n\n");

        sb.append("【KDJ (9,3,3)】\n");
        sb.append("K: ").append(kdjK).append(" | D: ").append(kdjD)
            .append(" | J: ").append(kdjJ).append(" → ").append(kdjDirection).append("\n\n");

        sb.append("【布林带 (20,2)】\n");
        sb.append("上轨: ").append(bollUpper).append(" | 中轨: ").append(bollMiddle)
            .append(" | 下轨: ").append(bollLower).append("\n");
        sb.append("价格位置: ").append(bollPosition).append("\n\n");

        sb.append("【成交量】\n");
        sb.append("最新量: ").append(fmtVol(latestVolume))
            .append(" | 20日均量: ").append(fmtVol(avgVolume20))
            .append(" | 量比: ").append(volRatio).append("\n");

        if (volDivergence != null && !volDivergence.equals("无背离"))
            sb.append("⚠ 量价背离: ").append(volDivergence).append("\n\n");
        else
            sb.append("\n");

        sb.append("【关键价位】\n");
        sb.append("支撑: ").append(support).append(" | 阻力: ").append(resistance).append("\n");

        return sb.toString();
    }

    // ── Helpers ────────────────────────────────────────────

    private static <T> T last(List<T> list) {
        return list.isEmpty() ? null : list.get(list.size() - 1);
    }

    private static <T> T lastBefore(List<T> list, int offset) {
        int i = list.size() - 1 - offset;
        return i >= 0 ? list.get(i) : null;
    }

    private static BigDecimal pctChange(BigDecimal now, BigDecimal prev) {
        if (prev == null || prev.signum() == 0) return BigDecimal.ZERO;
        return now.subtract(prev)
            .divide(prev, 4, RoundingMode.HALF_UP)
            .multiply(new BigDecimal("100")).setScale(2, RoundingMode.HALF_UP);
    }

    private static String maAlignment(BigDecimal ma5, BigDecimal ma10, BigDecimal ma20,
                                       BigDecimal prevMa5, BigDecimal prevMa10, BigDecimal prevMa20) {
        if (ma5 == null || ma10 == null || ma20 == null) return "数据不足";
        boolean nowBull = ma5.compareTo(ma10) > 0 && ma10.compareTo(ma20) > 0;
        boolean nowBear = ma5.compareTo(ma10) < 0 && ma10.compareTo(ma20) < 0;
        if (nowBull) return "多头排列";
        if (nowBear) return "空头排列";
        // Check for cross
        if (prevMa5 != null && prevMa10 != null) {
            boolean wasBelow = prevMa5.compareTo(prevMa10) < 0;
            boolean nowAbove = ma5.compareTo(ma10) > 0;
            if (wasBelow && nowAbove) return "MA5上穿MA10(金叉)";
            if (!wasBelow && !nowAbove && prevMa5.compareTo(prevMa10) > 0)
                return "MA5下穿MA10(死叉)";
        }
        return "交叉/缠绕";
    }

    private static String macdSignal(List<IndicatorCalc.MacdPoint> series) {
        if (series.size() < 3) return "数据不足";
        for (int lookback = 0; lookback < 5 && lookback < series.size() - 1; lookback++) {
            var prev = series.get(series.size() - 2 - lookback);
            var curr = series.get(series.size() - 1 - lookback);
            if (prev == null || curr == null
                || prev.dif() == null || prev.dea() == null
                || curr.dif() == null || curr.dea() == null) continue;
            boolean wasBelow = prev.dif().compareTo(prev.dea()) < 0;
            boolean nowAbove = curr.dif().compareTo(curr.dea()) > 0;
            if (wasBelow && nowAbove)
                return lookback == 0 ? "金叉(今日)" : "金叉(" + (lookback + 1) + "日前)";
            boolean wasAbove = prev.dif().compareTo(prev.dea()) > 0;
            boolean nowBelow = curr.dif().compareTo(curr.dea()) < 0;
            if (wasAbove && nowBelow)
                return lookback == 0 ? "死叉(今日)" : "死叉(" + (lookback + 1) + "日前)";
        }
        var latest = last(series);
        if (latest != null && latest.dif() != null && latest.dea() != null)
            return latest.dif().compareTo(latest.dea()) > 0 ? "多头持续" : "空头持续";
        return "无信号";
    }

    private static String rsiZone(BigDecimal rsi) {
        if (rsi == null) return "无数据";
        double v = rsi.doubleValue();
        if (v > 80) return "严重超买";
        if (v > 70) return "超买";
        if (v < 20) return "严重超卖";
        if (v < 30) return "超卖";
        if (v >= 50) return "中性偏强";
        return "中性偏弱";
    }

    private static String kdjDirection(List<IndicatorCalc.KdjPoint> series) {
        if (series.size() < 3) return "数据不足";
        var curr = last(series);
        var prev = lastBefore(series, 1);
        if (curr == null || prev == null || curr.k() == null || prev.k() == null)
            return "数据不足";
        int cmp = curr.k().compareTo(prev.k());
        if (cmp > 0) return "向上";
        if (cmp < 0) return "向下";
        return "走平";
    }

    private static String bollPosition(BigDecimal price,
                                        BigDecimal upper, BigDecimal middle, BigDecimal lower) {
        if (price == null || upper == null || middle == null || lower == null)
            return "数据不足";
        if (price.compareTo(upper) >= 0) return "触及/突破上轨";
        if (price.compareTo(middle) >= 0) return "中轨上方";
        if (price.compareTo(lower) > 0) return "中轨下方";
        return "触及/突破下轨";
    }

    private static String fmtPct(BigDecimal v) {
        if (v == null) return "N/A";
        return (v.signum() >= 0 ? "+" : "") + v + "%";
    }

    private static String fmtVol(long v) {
        if (v >= 100_000_000) return (v / 10_000_000) / 100.0 + "亿";
        if (v >= 10_000) return (v / 1_000) / 10.0 + "万";
        return Long.toString(v);
    }

    // ── Auto-generated accessors ──

    public TechnicalSummary {
        if (chg5d == null) chg5d = BigDecimal.ZERO;
        if (chg20d == null) chg20d = BigDecimal.ZERO;
        if (high60d == null) high60d = BigDecimal.ZERO;
        if (low60d == null) low60d = BigDecimal.ZERO;
        if (ma5 == null) ma5 = BigDecimal.ZERO;
        if (ma10 == null) ma10 = BigDecimal.ZERO;
        if (ma20 == null) ma20 = BigDecimal.ZERO;
        if (maAlignment == null) maAlignment = "数据不足";
        if (macdDif == null) macdDif = BigDecimal.ZERO;
        if (macdDea == null) macdDea = BigDecimal.ZERO;
        if (macdHist == null) macdHist = BigDecimal.ZERO;
        if (macdSignal == null) macdSignal = "无信号";
        if (rsi14 == null) rsi14 = BigDecimal.ZERO;
        if (rsiZone == null) rsiZone = "无数据";
        if (kdjK == null) kdjK = BigDecimal.ZERO;
        if (kdjD == null) kdjD = BigDecimal.ZERO;
        if (kdjJ == null) kdjJ = BigDecimal.ZERO;
        if (kdjDirection == null) kdjDirection = "无数据";
        if (bollUpper == null) bollUpper = BigDecimal.ZERO;
        if (bollMiddle == null) bollMiddle = BigDecimal.ZERO;
        if (bollLower == null) bollLower = BigDecimal.ZERO;
        if (bollPosition == null) bollPosition = "无数据";
        if (volRatio == null) volRatio = BigDecimal.ONE;
        if (support == null) support = BigDecimal.ZERO;
        if (resistance == null) resistance = BigDecimal.ZERO;
        if (volDivergence == null) volDivergence = "无背离";
    }

    // ── Weekly summary ─────────────────────────────────────

    /** Aggregates daily bars into weekly bars and computes key weekly indicators. */
    public static WeeklySummary computeWeekly(List<? extends KLineBar> daily) {
        if (daily == null || daily.size() < 5) return null;
        var weekly = new ArrayList<KLineBar>() {};
        // Simple weekly aggregation: group by ISO week
        var weekBars = new LinkedHashMap<String, ArrayList<KLineBar>>();
        var format = java.time.format.DateTimeFormatter.ofPattern("YYYY-'W'ww");
        for (var b : daily) {
            String wk = b.date().format(format);
            weekBars.computeIfAbsent(wk, k -> new ArrayList<>()).add(b);
        }
        for (var list : weekBars.values()) {
            if (list.size() < 3) continue;
            var open = list.get(0).open();
            var close = list.get(list.size() - 1).close();
            var high = list.stream().map(KLineBar::high).max(Comparator.naturalOrder()).orElse(close);
            var low = list.stream().map(KLineBar::low).min(Comparator.naturalOrder()).orElse(close);
            var vol = list.stream().mapToLong(KLineBar::volume).sum();
            weekly.add(new KLineBar() {
                public LocalDate date() { return list.get(list.size()-1).date(); }
                public BigDecimal open() { return open; }
                public BigDecimal high() { return high; }
                public BigDecimal low() { return low; }
                public BigDecimal close() { return close; }
                public long volume() { return vol; }
                public BigDecimal amount() { return BigDecimal.ZERO; }
            });
        }
        return new WeeklySummary(weekly);
    }

    public record WeeklySummary(List<KLineBar> bars, String trend, String maAlignment) {
        WeeklySummary(List<KLineBar> bars) {
            this(bars, computeTrend(bars), computeWeeklyMaAlign(bars));
        }
        public String toPromptContext() {
            if (bars.isEmpty()) return "周线数据不足\n";
            var last = bars.get(bars.size() - 1);
            var closes = bars.stream().map(KLineBar::close).toList();
            var ma5w = last(IndicatorCalc.ma(closes, 5));
            var sb = new StringBuilder("=== 周线分析 (")
                .append(bars.size()).append(" 周) ===\n");
            sb.append("最新周收盘: ").append(last.close())
                .append(" 开:").append(last.open())
                .append(" 高:").append(last.high())
                .append(" 低:").append(last.low()).append("\n");
            sb.append("周趋势: ").append(trend()).append("\n");
            sb.append("周MA5: ").append(ma5w != null ? ma5w : "-")
                .append(" | 排列: ").append(maAlignment()).append("\n");
            sb.append("多周期共振方向: ").append(resonance()).append("\n");
            return sb.toString();
        }
        private String resonance() {
            if ("上升".equals(trend()) && "多头".equals(maAlignment())) return "周线看多";
            if ("下降".equals(trend()) && "空头".equals(maAlignment())) return "周线看空";
            return "周线方向不明确";
        }
        private static String computeTrend(List<KLineBar> bars) {
            if (bars.size() < 4) return "数据不足";
            int n = bars.size();
            var firstClose = bars.get(Math.max(0, n - 8)).close();
            var lastClose = bars.get(n - 1).close();
            return lastClose.compareTo(firstClose) > 0 ? "上升" : "下降";
        }
        private static String computeWeeklyMaAlign(List<KLineBar> bars) {
            var closes = bars.stream().map(KLineBar::close).toList();
            var ma5w = last(IndicatorCalc.ma(closes, 5));
            var ma10w = last(IndicatorCalc.ma(closes, 10));
            if (ma5w == null || ma10w == null) return "数据不足";
            return ma5w.compareTo(ma10w) > 0 ? "多头" : "空头";
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Monthly aggregation from daily bars
    // ═══════════════════════════════════════════════════════════════

    public static MonthlySummary computeMonthly(List<? extends KLineBar> daily) {
        if (daily == null || daily.size() < 20) return null;
        var monthly = new ArrayList<KLineBar>() {};
        var monthBars = new LinkedHashMap<java.time.YearMonth, ArrayList<KLineBar>>();
        for (var b : daily) {
            var ym = java.time.YearMonth.from(b.date());
            monthBars.computeIfAbsent(ym, k -> new ArrayList<>()).add(b);
        }
        for (var list : monthBars.values()) {
            if (list.size() < 10) continue;
            var open = list.get(0).open();
            var close = list.get(list.size() - 1).close();
            var high = list.stream().map(KLineBar::high).max(Comparator.naturalOrder()).orElse(close);
            var low = list.stream().map(KLineBar::low).min(Comparator.naturalOrder()).orElse(close);
            var vol = list.stream().mapToLong(KLineBar::volume).sum();
            monthly.add(new KLineBar() {
                public LocalDate date() { return list.get(list.size()-1).date(); }
                public BigDecimal open() { return open; }
                public BigDecimal high() { return high; }
                public BigDecimal low() { return low; }
                public BigDecimal close() { return close; }
                public long volume() { return vol; }
                public BigDecimal amount() { return BigDecimal.ZERO; }
            });
        }
        return new MonthlySummary(monthly);
    }

    public record MonthlySummary(List<KLineBar> bars, String trend, String maAlignment) {
        MonthlySummary(List<KLineBar> bars) {
            this(bars, computeMonthlyTrend(bars), computeMonthlyMaAlign(bars));
        }
        public String toPromptContext() {
            if (bars.isEmpty()) return "月线数据不足\n";
            var last = bars.get(bars.size() - 1);
            var sb = new StringBuilder("=== 月线分析 (")
                .append(bars.size()).append(" 月) ===\n");
            sb.append("最新月收盘: ").append(last.close())
                .append(" 开:").append(last.open())
                .append(" 高:").append(last.high())
                .append(" 低:").append(last.low()).append("\n");
            sb.append("月趋势: ").append(trend()).append("\n");
            sb.append("月线方向: ").append(resonance()).append("\n");
            return sb.toString();
        }
        private String resonance() {
            if ("上升".equals(trend()) && "多头".equals(maAlignment())) return "月线看多(长周期确认)";
            if ("下降".equals(trend()) && "空头".equals(maAlignment())) return "月线看空(长周期压力)";
            if ("上升".equals(trend())) return "月线上升但排列分歧";
            if ("下降".equals(trend())) return "月线下降但排列分歧";
            return "月线方向不明确";
        }
        private static String computeMonthlyTrend(List<KLineBar> bars) {
            if (bars.size() < 3) return "数据不足";
            int n = bars.size();
            var firstClose = bars.get(Math.max(0, n - 6)).close();
            var lastClose = bars.get(n - 1).close();
            return lastClose.compareTo(firstClose) > 0 ? "上升" : "下降";
        }
        private static String computeMonthlyMaAlign(List<KLineBar> bars) {
            var closes = bars.stream().map(KLineBar::close).toList();
            var ma3 = last(IndicatorCalc.ma(closes, 3));
            var ma6 = last(IndicatorCalc.ma(closes, 6));
            if (ma3 == null || ma6 == null) return "数据不足";
            return ma3.compareTo(ma6) > 0 ? "多头" : "空头";
        }
    }
}
