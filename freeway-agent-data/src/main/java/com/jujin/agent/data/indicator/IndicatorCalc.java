package com.jujin.agent.data.indicator;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure Java technical indicator calculations — zero external dependencies.
 * All methods accept pre-extracted OHLCV arrays and work with any K-line source.
 *
 * <p>Python equivalents from global-stock-data are preserved in method docs.
 */
public final class IndicatorCalc {

    private IndicatorCalc() {}

    // ═══════════════════════════════════════════════════════════
    // MA / EMA
    // ═══════════════════════════════════════════════════════════

    /** Simple Moving Average for one period. */
    public static List<BigDecimal> ma(List<BigDecimal> values, int period) {
        List<BigDecimal> result = new ArrayList<>();
        for (int i = 0; i < values.size(); i++) {
            if (i < period - 1) { result.add(null); continue; }
            BigDecimal sum = BigDecimal.ZERO;
            for (int j = i - period + 1; j <= i; j++) sum = sum.add(values.get(j));
            result.add(sum.divide(new BigDecimal(period), 4, RoundingMode.HALF_UP));
        }
        return result;
    }

    /** Exponential Moving Average. */
    public static List<BigDecimal> ema(List<BigDecimal> values, int period) {
        if (values.isEmpty()) return List.of();
        List<BigDecimal> result = new ArrayList<>();
        BigDecimal k = new BigDecimal("2").divide(new BigDecimal(period + 1), 8, RoundingMode.HALF_UP);
        result.add(values.get(0)); // first EMA = first value
        for (int i = 1; i < values.size(); i++) {
            // ema[i] = val[i] * k + ema[i-1] * (1-k)
            BigDecimal prev = result.get(i - 1);
            BigDecimal oneMinusK = BigDecimal.ONE.subtract(k);
            result.add(values.get(i).multiply(k).add(prev.multiply(oneMinusK))
                .setScale(4, RoundingMode.HALF_UP));
        }
        return result;
    }

    // ═══════════════════════════════════════════════════════════
    // MACD
    // ═══════════════════════════════════════════════════════════

    public record MacdPoint(int index, BigDecimal dif, BigDecimal dea, BigDecimal macdHist) {}

    /**
     * MACD (Moving Average Convergence Divergence).
     * <p>dif = EMA(fast) - EMA(slow), dea = EMA(signal) of dif, macd_hist = (dif - dea) * 2
     */
    public static List<MacdPoint> macd(List<BigDecimal> closes, int fast, int slow, int signal) {
        List<BigDecimal> emaFast = ema(closes, fast);
        List<BigDecimal> emaSlow = ema(closes, slow);
        List<BigDecimal> difs = new ArrayList<>();
        for (int i = 0; i < closes.size(); i++) {
            difs.add(emaFast.get(i).subtract(emaSlow.get(i)).setScale(4, RoundingMode.HALF_UP));
        }
        List<BigDecimal> deas = ema(difs, signal);
        List<MacdPoint> result = new ArrayList<>();
        for (int i = 0; i < closes.size(); i++) {
            BigDecimal dif = difs.get(i), dea = deas.get(i);
            result.add(new MacdPoint(i, dif, dea,
                dif.subtract(dea).multiply(new BigDecimal("2")).setScale(4, RoundingMode.HALF_UP)));
        }
        return result;
    }

    /** Default MACD(12, 26, 9). */
    public static List<MacdPoint> macd(List<BigDecimal> closes) {
        return macd(closes, 12, 26, 9);
    }

    // ═══════════════════════════════════════════════════════════
    // RSI
    // ═══════════════════════════════════════════════════════════

    /**
     * RSI (Relative Strength Index).
     * <p>RSI > 70 = overbought, RSI < 30 = oversold.
     */
    public static List<BigDecimal> rsi(List<BigDecimal> closes, int period) {
        List<BigDecimal> result = new ArrayList<>();
        for (int i = 0; i < closes.size(); i++) {
            if (i < period) { result.add(null); continue; }
            BigDecimal avgGain = BigDecimal.ZERO, avgLoss = BigDecimal.ZERO;
            for (int j = i - period + 1; j <= i; j++) {
                BigDecimal diff = closes.get(j).subtract(closes.get(j - 1));
                if (diff.signum() > 0) avgGain = avgGain.add(diff);
                else avgLoss = avgLoss.add(diff.negate());
            }
            avgGain = avgGain.divide(new BigDecimal(period), 8, RoundingMode.HALF_UP);
            avgLoss = avgLoss.divide(new BigDecimal(period), 8, RoundingMode.HALF_UP);
            if (avgLoss.signum() == 0) {
                result.add(new BigDecimal("100"));
            } else {
                BigDecimal rs = avgGain.divide(avgLoss, 8, RoundingMode.HALF_UP);
                result.add(new BigDecimal("100").subtract(
                    new BigDecimal("100").divide(BigDecimal.ONE.add(rs), 4, RoundingMode.HALF_UP)));
            }
        }
        return result;
    }

    // ═══════════════════════════════════════════════════════════
    // KDJ
    // ═══════════════════════════════════════════════════════════

    public record KdjPoint(int index, BigDecimal k, BigDecimal d, BigDecimal j) {}

    /**
     * KDJ stochastic oscillator.
     * <p>K/D > 80 = overbought, K/D < 20 = oversold. J > 100 or J < 0 = extreme.
     * @param highs high prices
     * @param lows low prices
     * @param closes close prices
     * @param n RSV period (default 9)
     * @param m1 K smoothing (default 3)
     * @param m2 D smoothing (default 3)
     */
    public static List<KdjPoint> kdj(List<BigDecimal> highs, List<BigDecimal> lows,
                                      List<BigDecimal> closes, int n, int m1, int m2) {
        BigDecimal kVal = new BigDecimal("50");
        BigDecimal dVal = new BigDecimal("50");
        BigDecimal m1d = new BigDecimal(m1);
        BigDecimal m2d = new BigDecimal(m2);
        List<KdjPoint> result = new ArrayList<>();
        for (int i = 0; i < closes.size(); i++) {
            if (i < n - 1) { result.add(new KdjPoint(i, null, null, null)); continue; }
            BigDecimal highN = highs.get(i), lowN = lows.get(i);
            for (int j = i - n + 1; j <= i; j++) {
                if (highs.get(j).compareTo(highN) > 0) highN = highs.get(j);
                if (lows.get(j).compareTo(lowN) < 0) lowN = lows.get(j);
            }
            BigDecimal range = highN.subtract(lowN);
            BigDecimal rsv;
            if (range.signum() == 0) {
                rsv = new BigDecimal("50");
            } else {
                rsv = closes.get(i).subtract(lowN)
                    .divide(range, 8, RoundingMode.HALF_UP)
                    .multiply(new BigDecimal("100"));
            }
            // K = (1/m1)*RSV + (1-1/m1)*K_prev
            kVal = rsv.divide(m1d, 8, RoundingMode.HALF_UP)
                .add(kVal.multiply(BigDecimal.ONE.subtract(
                    BigDecimal.ONE.divide(m1d, 8, RoundingMode.HALF_UP))));
            // D = (1/m2)*K + (1-1/m2)*D_prev
            dVal = kVal.divide(m2d, 8, RoundingMode.HALF_UP)
                .add(dVal.multiply(BigDecimal.ONE.subtract(
                    BigDecimal.ONE.divide(m2d, 8, RoundingMode.HALF_UP))));
            BigDecimal jVal = kVal.multiply(new BigDecimal("3"))
                .subtract(dVal.multiply(new BigDecimal("2")));
            result.add(new KdjPoint(i,
                kVal.setScale(2, RoundingMode.HALF_UP),
                dVal.setScale(2, RoundingMode.HALF_UP),
                jVal.setScale(2, RoundingMode.HALF_UP)));
        }
        return result;
    }

    /** Default KDJ(9, 3, 3). */
    public static List<KdjPoint> kdj(List<BigDecimal> highs, List<BigDecimal> lows,
                                      List<BigDecimal> closes) {
        return kdj(highs, lows, closes, 9, 3, 3);
    }

    // ═══════════════════════════════════════════════════════════
    // Bollinger Bands
    // ═══════════════════════════════════════════════════════════

    public record BollPoint(BigDecimal upper, BigDecimal middle, BigDecimal lower, BigDecimal bandwidth) {}

    /**
     * Bollinger Bands.
     * <p>Price near upper = overbought, near lower = oversold, bandwidth narrowing = breakout coming.
     * @param closes close prices
     * @param period MA period (default 20)
     * @param numStd standard deviation multiplier (default 2.0)
     */
    public static List<BollPoint> bollinger(List<BigDecimal> closes, int period, BigDecimal numStd) {
        List<BollPoint> result = new ArrayList<>();
        for (int i = 0; i < closes.size(); i++) {
            if (i < period - 1) { result.add(new BollPoint(null, null, null, null)); continue; }
            BigDecimal sum = BigDecimal.ZERO;
            for (int j = i - period + 1; j <= i; j++) sum = sum.add(closes.get(j));
            BigDecimal ma = sum.divide(new BigDecimal(period), 4, RoundingMode.HALF_UP);
            // std dev
            BigDecimal varSum = BigDecimal.ZERO;
            for (int j = i - period + 1; j <= i; j++) {
                BigDecimal diff = closes.get(j).subtract(ma);
                varSum = varSum.add(diff.multiply(diff));
            }
            BigDecimal variance = varSum.divide(new BigDecimal(period), 8, RoundingMode.HALF_UP);
            BigDecimal std = new BigDecimal(Math.sqrt(variance.doubleValue()))
                .setScale(4, RoundingMode.HALF_UP);
            BigDecimal upper = ma.add(std.multiply(numStd)).setScale(4, RoundingMode.HALF_UP);
            BigDecimal lower = ma.subtract(std.multiply(numStd)).setScale(4, RoundingMode.HALF_UP);
            BigDecimal bw = upper.subtract(lower)
                .divide(ma, 4, RoundingMode.HALF_UP)
                .multiply(new BigDecimal("100"));
            result.add(new BollPoint(upper, ma, lower, bw));
        }
        return result;
    }

    /** Default Bollinger(20, 2.0). */
    public static List<BollPoint> bollinger(List<BigDecimal> closes) {
        return bollinger(closes, 20, new BigDecimal("2"));
    }
}
