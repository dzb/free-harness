package com.jujin.harness.strategy.momentum;

import com.jujin.harness.backtest.PortfolioManager;

/**
 * 动量交易参数 — 出场(双确认) + 仓位 + 去弱留强。
 */
public record MomentumTradeParams(
    int     holdCount,          // 实际持仓数
    double  singleMaxPct,       // 单票目标上限% (镜像 RiskProfile.maxPositionPct)
    double  cashBufferPct,      // 账户级机动现金缓冲%
    double  signalFloor,        // 个股信号反转(动量分跌破)
    double  trailingDrawdown,   // 盈利持仓峰值回撤阈值(双确认出场)
    int     weakCutCount,       // 去弱留强: 每轮砍掉最弱的几只
    int     minHoldingTradingDays,  // 最短持有交易日(期内不评估出场)
    int     confirmTradingDays, // 进场确认期(交易日): 首仓→观察→补满
    double  entryGate,          // 通用入场门控(动量分阈值)
    boolean noHardStop,         // 无硬止损
    double  stopLoss            // 价格硬止损
) {
    public static MomentumTradeParams defaults() {
        return new MomentumTradeParams(5, 100, 0, 35, 0.20, 1, 0, 3, 58, false, 0.10);
    }

    /** 组合级金字塔风控 — 动量: 盈利加仓, 峰值回撤双确认出场。 */
    public PortfolioManager.PyramidParams pyramid() {
        return new PortfolioManager.PyramidParams(1, 0.05, 1, 4, 0.001,
            noHardStop() ? 1.0 : stopLoss(), 0.20, 0.20, 0.10);
    }
}