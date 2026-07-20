package com.jujin.agent.strategy;

import com.jujin.agent.data.KLineBar;

import java.util.List;

/**
 * 市场择时评分 — 基于基准指数的趋势、波动率、回撤判断风险偏好。
 *
 * <p>满分 100 = 风险偏好（满仓），0 = 风险规避（空仓现金）。四维度:
 * 趋势方向(40) / 波动率(25) / 回撤深度(25) / 成交量(10)。
 *
 * <p>阈值可通过 {@link #score(List, TimingParams)} 传入自定义参数,
 * 默认 {@link TimingParams#DEFAULT} = 现状 hardcode 值(回归保护)。
 */
public final class TimingScoreUtil {

    private TimingScoreUtil() {}

    /** 择时阈值参数(默认 = 现状 hardcode)。 */
    public record TimingParams(
        /* MA 周期 */
        int maShort, int maMid, int maLong,
        /* 趋势方向分值 */
        int bullishScore, int mildBullScore, int bearishScore, int mildBearScore,
        /* 回撤分档: 阈值 [+bonus 或 -penalty] */
        double ddLowThresh, int ddLowScore, double ddNormThresh, int ddNormScore,
        double ddBearThresh, int ddBearPenalty, double ddDeepBearThresh, int ddDeepBearPenalty,
        /* 波动率 */
        double volLow, int volLowScore, double volNorm, int volNormScore,
        double volHigh, int volHighPenalty, double volExtreme, int volExtremePenalty,
        /* 量比 */
        double vrHigh, int vrHighScore, double vrNorm, int vrNormScore,
        double vrLow, int vrLowPenalty
    ) {
        public static final TimingParams DEFAULT = new TimingParams(
            10, 20, 60,
            20, 10, -20, -10,
            0.05, 15, 0.10, 5, 0.15, -10, 0.20, -20,
            0.15, 15, 0.25, 5, 0.30, -5, 0.40, -15,
            1.5, 8, 1.0, 3, 0.5, -3
        );
    }

    public static double score(List<? extends KLineBar> benchmarkBars) {
        return score(benchmarkBars, TimingParams.DEFAULT);
    }

    public static double score(List<? extends KLineBar> benchmarkBars, TimingParams p) {
        if (benchmarkBars == null || benchmarkBars.size() < Math.max(p.maShort, p.maLong))
            return 50;

        int n = benchmarkBars.size();
        double score = 50;

        // 1. 趋势方向 (满分 40)
        double ma20 = ma(benchmarkBars, n, p.maMid);
        double ma10 = ma(benchmarkBars, n, p.maShort);
        double ma60 = ma(benchmarkBars, n, p.maLong);
        double today = benchmarkBars.get(n - 1).close().doubleValue();

        if (today > ma20 && ma10 > ma20 && ma20 > ma60)
            score += p.bullishScore;
        else if (today > ma20)
            score += p.mildBullScore;
        else if (today < ma60)
            score += p.bearishScore;
        else if (today < ma20)
            score += p.mildBearScore;

        // 2. 波动率 (满分 25)
        double vol = volatility(benchmarkBars, n, p.maMid);
        if (vol < p.volLow) score += p.volLowScore;
        else if (vol < p.volNorm) score += p.volNormScore;
        else if (vol > p.volExtreme) score += p.volExtremePenalty;
        else if (vol > p.volHigh) score += p.volHighPenalty;

        // 3. 回撤深度 (满分 25)
        double max60 = max(benchmarkBars, n, p.maLong);
        double drawdown = (max60 - today) / max60;
        if (drawdown < p.ddLowThresh) score += p.ddLowScore;
        else if (drawdown < p.ddNormThresh) score += p.ddNormScore;
        else if (drawdown > p.ddDeepBearThresh) score += p.ddDeepBearPenalty;
        else if (drawdown > p.ddBearThresh) score += p.ddBearPenalty;

        // 4. 成交量 (满分 10)
        double todayVol = benchmarkBars.get(n - 1).volume();
        double avg20Vol = avgVolume(benchmarkBars, n, p.maMid);
        double volRatio = avg20Vol > 0 ? todayVol / avg20Vol : 1;
        if (volRatio > p.vrHigh) score += p.vrHighScore;
        else if (volRatio > p.vrNorm) score += p.vrNormScore;
        else if (volRatio < p.vrLow) score += p.vrLowPenalty;

        return clamp(score);
    }

    // ── 低层辅助 ──

    private static double ma(List<? extends KLineBar> bars, int n, int period) {
        double sum = 0; int count = 0;
        for (int i = Math.max(0, n - period); i < n; i++) {
            sum += bars.get(i).close().doubleValue(); count++;
        }
        return count > 0 ? sum / count : 0;
    }

    private static double max(List<? extends KLineBar> bars, int n, int period) {
        double m = 0;
        for (int i = Math.max(0, n - period); i < n; i++) {
            double v = bars.get(i).close().doubleValue();
            if (v > m) m = v;
        }
        return m;
    }

    private static double volatility(List<? extends KLineBar> bars, int n, int period) {
        if (n < period + 1) return 0;
        double sum = 0; int count = 0;
        for (int i = Math.max(1, n - period); i < n; i++) {
            double prev = bars.get(i - 1).close().doubleValue();
            double cur = bars.get(i).close().doubleValue();
            if (prev > 0) {
                double r = (cur - prev) / prev;
                sum += r * r;
                count++;
            }
        }
        return count > 0 ? Math.sqrt(sum / count) * Math.sqrt(252) : 0;
    }

    private static double avgVolume(List<? extends KLineBar> bars, int n, int period) {
        double sum = 0; int count = 0;
        for (int i = Math.max(0, n - period); i < n; i++) {
            sum += bars.get(i).volume(); count++;
        }
        return count > 0 ? sum / count : 0;
    }

    private static double clamp(double v) { return Math.max(0, Math.min(100, v)); }

    // ═══════════════════════════════════════════════════════════════
    // 趋势研判 — 大周期方向判断(用于MOMENTUM择时空仓决策)
    // ═══════════════════════════════════════════════════════════════

    /** 趋势状态 */
    public enum TrendRegime { BULL, CHOP, BEAR }

    /**
     * 研判当前市场趋势状态 — 200日均线是牛熊分界线。
     * <ul>
     *   <li>BULL: 价格>200MA → 可重仓
     *   <li>BEAR: 价格<200MA → 减仓/空仓
     * </ul>
     */
    public static TrendRegime regime(List<? extends KLineBar> bars) {
        if (bars == null || bars.size() < 200) return TrendRegime.CHOP;

        int n = bars.size();
        double close = bars.get(n - 1).close().doubleValue();
        double ma200 = ma(bars, n, 200);

        return close > ma200 ? TrendRegime.BULL : TrendRegime.BEAR;
    }
}
