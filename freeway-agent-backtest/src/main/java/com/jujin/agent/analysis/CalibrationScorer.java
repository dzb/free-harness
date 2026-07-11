package com.jujin.agent.analysis;

/**
 * 校准综合评分器 — 复合多个指标，避免单指标被游戏。
 *
 * <pre>
 * 综合分 = sharpe×0.4 + sortino×0.2 + calmar×0.2 + (return/maxDd)×0.2
 *
 * 硬过滤:
 *   - maxDrawdown > 30% → 直接淘汰
 *   - winRate < 35%   → 直接淘汰
 * </pre>
 */
public final class CalibrationScorer {

    private static final double MAX_DRAWDOWN_CUTOFF = 0.30;
    private static final double MIN_WIN_RATE = 0.35;

    private CalibrationScorer() {}

    /** 计算复合校准分。返回负值表示被硬过滤淘汰。 */
    public static double score(BacktestMetrics m) {
        // 硬过滤
        if (Math.abs(m.maxDrawdown()) > MAX_DRAWDOWN_CUTOFF) return -1;
        if (m.winRate() < MIN_WIN_RATE) return -1;

        double excessReturn = m.annualizedReturn() - 0.025; // 超额收益

        double sharpeScore    = Math.max(0, m.sharpe()) * 0.4;
        double sortinoScore   = Math.max(0, m.sortino()) * 0.2;
        double calmarScore    = Math.max(0, m.calmar()) * 0.2;
        double returnRiskScore = excessReturn > 0 && m.maxDrawdown() > 0
            ? (excessReturn / m.maxDrawdown()) * 0.2 : 0;

        return sharpeScore + sortinoScore + calmarScore + returnRiskScore;
    }

    /** 过拟合检测：测试集夏普与训练集夏普差 > 30% 则警告。 */
    public static boolean isOverfit(double trainSharpe, double testSharpe) {
        if (trainSharpe <= 0) return false;
        double ratio = testSharpe / trainSharpe;
        return ratio < 0.70;  // 测试集夏普不到训练集的 70%
    }
}
