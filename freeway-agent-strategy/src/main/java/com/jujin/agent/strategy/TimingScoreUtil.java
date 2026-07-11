package com.jujin.agent.strategy;

import com.jujin.agent.data.KLineBar;

import java.util.List;

/**
 * 市场择时评分 — 基于基准指数的趋势、波动率、回撤判断风险偏好。
 *
 * <pre>
 * 满分 100 = 风险偏好（满仓），0 = 风险规避（空仓现金）
 *
 * 四条规则：
 * 1. 趋势方向 (40分): MA20 斜率方向
 * 2. 波动率 (25分): 低波加分，高波扣分
 * 3. 回撤深度 (25分): 深回撤→防御
 * 4. 成交量 (10分): 缩量→观望
 * </pre>
 */
public final class TimingScoreUtil {

    private TimingScoreUtil() {}

    public static double score(List<? extends KLineBar> benchmarkBars) {
        if (benchmarkBars == null || benchmarkBars.size() < 20) return 50;

        int n = benchmarkBars.size();
        double score = 50;

        // 1. 趋势方向 (40分): 今日 vs 20日前 MA 位置
        double ma20 = ma(benchmarkBars, n, 20);
        double ma10 = ma(benchmarkBars, n, 10);
        double ma60 = ma(benchmarkBars, n, 60);
        double today = benchmarkBars.get(n - 1).close().doubleValue();

        if (today > ma20 && ma10 > ma20 && ma20 > ma60) score += 20;  // 多头排列: 短>中>长
        else if (today > ma20) score += 10;                     // 站上 MA20
        else if (today < ma60) score -= 20;                     // 跌破 MA60
        else if (today < ma20) score -= 10;

        // 2. 波动率 (25分): 20日年化波动率
        double vol = volatility(benchmarkBars, n, 20);
        if (vol < 0.15) score += 15;          // 低波 → 安全
        else if (vol < 0.25) score += 5;      // 正常
        else if (vol > 0.40) score -= 15;     // 高波 → 危险
        else if (vol > 0.30) score -= 5;

        // 3. 回撤深度 (25分): 当前价格距离 60 日高点的回撤幅度
        double max60 = max(benchmarkBars, n, 60);
        double drawdown = (max60 - today) / max60;
        if (drawdown < 0.05) score += 15;         // 接近高点
        else if (drawdown < 0.10) score += 5;
        else if (drawdown > 0.20) score -= 20;    // 深度回调 → 减仓
        else if (drawdown > 0.15) score -= 10;

        // 4. 成交量 (10分): 今日相对 20 日均量
        double todayVol = benchmarkBars.get(n - 1).volume();
        double avg20Vol = avgVolume(benchmarkBars, n, 20);
        double volRatio = avg20Vol > 0 ? todayVol / avg20Vol : 1;
        if (volRatio > 1.5) score += 8;
        else if (volRatio > 1.0) score += 3;
        else if (volRatio < 0.5) score -= 3;

        return clamp(score);
    }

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
}
