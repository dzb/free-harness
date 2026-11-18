package com.jujin.harness.strategy.garp;

import com.jujin.harness.backtest.portfolio.BacktestPortfolio;

/**
 * GARP 交易参数 — 出场(止盈/时间止损/信号反转) + 月度换股审视。
 */
public record GarpTradeParams(
    int     holdCount,          // 实际持仓数
    double  singleMaxPct,       // 单票目标上限% (镜像 RiskProfile.maxPositionPct)
    double  cashBufferPct,      // 账户级机动现金缓冲%
    int     maxHoldingCalendarDays, // 时间止损: 最长持有自然日
    double  scoreFloor,         // 信号反转: garp分跌破
    int     minHoldingTradingDays,  // 最短持有交易日(期内不评估换股)
    int     reviewIntervalTradingDays, // 月度换股审视周期(交易日)
    double  replaceDelta,       // 换股: 候选评分差 > 此值才替换
    double  entryGate,          // 入场门控(garp分阈值)
    boolean noHardStop,         // 无硬止损
    double  takeProfit          // 价格止盈
) {
    public static GarpTradeParams defaults() {
        return new GarpTradeParams(5, 15, 5, 150, 35, 45, 45, 20, 35, true, 0.30);
    }

    /** 组合级金字塔风控 — GARP: 无硬止损, 止盈+5%移动止盈。
     * 加仓间隔 5 交易日(原 1 天翻倍过激, 数周内滚成重仓后回撤清仓)。 */
    public BacktestPortfolio.PyramidParams pyramid() {
        double trailing = Math.max(0.20, takeProfit() + 0.05);
        return new BacktestPortfolio.PyramidParams(1, 0.05, 5, 4, 0.05,
            1.0, trailing, trailing, 0.10);
    }
}