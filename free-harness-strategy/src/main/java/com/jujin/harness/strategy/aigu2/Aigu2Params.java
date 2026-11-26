package com.jujin.harness.strategy.aigu2;

import com.jujin.harness.backtest.portfolio.BacktestPortfolio;

/**
 * 艾古2 交易参数 — 框架原生策略，独立的仓位/风控默认值。
 *
 * <p>与旧 aigu 的区别不在参数表，而在决策流：候选按框架置信度排序（不再混排名分），
 * 新开仓受组合回撤风险预算约束，持仓退出只看框架否决 + 分段止盈 + 时间止损。
 */
public record Aigu2Params(
    int holdCount,
    double singleMaxPct,
    double cashBufferPct,
    double firstEntryPct,
    double stopLoss,
    double trailing,
    double trailingExit,
    int maxHoldingCalendarDays,
    int scanTopN,
    double minSignalConfidence
) {

    public static Aigu2Params defaults() {
        // 槽位/首仓沿用 12/7% 的已验证结构，便于与旧 aigu 在同一仓位框架下比较
        return new Aigu2Params(
            Integer.getInteger("aigu2.holdCount", 12),
            18,
            10,
            com.jujin.harness.market.CalibrationSettings.num("aigu2.firstEntryPct", 0.07),
            0.08,
            0.15,
            0.25,
            60,
            50,
            com.jujin.harness.market.CalibrationSettings.num("aigu2.minConfidence", 0)
        );
    }

    /** 组合级金字塔风控 — 与旧 aigu 同一套硬止损/移动止盈（风险参数不是策略差异）。 */
    public BacktestPortfolio.PyramidParams pyramid() {
        return new BacktestPortfolio.PyramidParams(1, 0.05, 5, 0, 0.05,
            stopLoss(), trailing(), trailingExit(), 0.10,
            0.12);
    }
}
