package com.jujin.agent.backtest;

/**
 * 校准综合评分器 — 复合多个指标，避免单指标被游戏。
 *
 * <pre>
 * 综合分 = sharpe×0.4 + sortino×0.2 + calmar×0.2 + (超额收益/回撤)×0.2
 *
 * 过滤:
 *   - winRate < 35% → 直接淘汰
 *   - maxDrawdown > 30% → 渐进惩罚 (dd-15%)×0.3, 不再硬砍
 * </pre>
 */
public final class CalibrationScorer {

    private static final double MIN_WIN_RATE = 0.35;
    private static final double DD_PENALTY_THRESHOLD = 0.15;
    private static final double DD_PENALTY_K = 0.3;

    private CalibrationScorer() {}

    /** 计算复合校准分。返回负值表示被硬过滤淘汰。 */
    public static double score(BacktestMetrics m) {
        if (m.winRate() < MIN_WIN_RATE) return -1;

        double excessReturn = m.annualizedReturn() - 0.025;

        double sharpeScore    = Math.max(0, m.sharpe()) * 0.4;
        double sortinoScore   = Math.max(0, m.sortino()) * 0.2;
        double calmarScore    = Math.max(0, m.calmar()) * 0.2;
        double returnRiskScore = excessReturn > 0 && m.maxDrawdown() > 0
            ? (excessReturn / m.maxDrawdown()) * 0.2 : 0;

        double score = sharpeScore + sortinoScore + calmarScore + returnRiskScore;

        // 渐进回撤惩罚: dd>15% 部分扣分
        if (m.maxDrawdown() > DD_PENALTY_THRESHOLD) {
            score -= DD_PENALTY_K * (m.maxDrawdown() - DD_PENALTY_THRESHOLD);
        }
        return score;
    }

    /** 过拟合检测。 */
    public static boolean isOverfit(double trainSharpe, double testSharpe) {
        if (trainSharpe <= 0) return false;
        return (testSharpe / trainSharpe) < 0.70;
    }
}
