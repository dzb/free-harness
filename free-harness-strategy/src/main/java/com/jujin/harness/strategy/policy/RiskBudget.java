package com.jujin.harness.strategy.policy;

/**
 * 组合回撤风险预算 — 只缩放**新开仓**，不改入场/出场。
 *
 * <p>两档：回撤达到 warn 阈值 → warnScale；达到 severe 阈值 → severeScale。
 * 阈值 <=0 表示该档关闭。语义与旧 aigu 的 risk-budget 一致，供 aigu / aigu2 共用。
 */
public final class RiskBudget {

    private RiskBudget() {}

    /** 当前组合回撤（0~1）；峰值未建立时返回 0。 */
    public static double drawdown(double peakNav, double nav) {
        return peakNav > 0 ? Math.max(0, 1 - nav / peakNav) : 0;
    }

    public static double scale(double drawdown, double warnDd, double severeDd,
                               double warnScale, double severeScale) {
        if (severeDd > 0 && drawdown >= severeDd) return severeScale;
        if (warnDd > 0 && drawdown >= warnDd) return warnScale;
        return 1.0;
    }
}
