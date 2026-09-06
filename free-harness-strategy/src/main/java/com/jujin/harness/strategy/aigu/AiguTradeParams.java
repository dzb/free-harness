package com.jujin.harness.strategy.aigu;

import com.jujin.harness.backtest.PortfolioManager;

/**
 * 艾古交易参数 — 形态事件驱动 + 严格止损(原文第六章: "要严格设立止损")。
 *
 * <p>与因子策略不同: 入场由 R 规则触发(R2逆击/R3回吐完成/R4双底/R8缩量见底),
 * 否决一票反对(R1盘整/空头逆击/出货日); 出场以硬止损+移动止盈为主。
 */
public record AiguTradeParams(
    int     holdCount,          // 实际持仓数
    double  singleMaxPct,       // 单票目标上限%
    double  cashBufferPct,      // 账户级机动现金缓冲%
    double  firstEntryPct,      // 首仓 = 净值 × 此比例 (形态确认即给足仓位)
    double  stopLoss,           // 硬止损(严格设立)
    double  trailing,           // 盈利后峰值回撤减半阈值
    double  trailingExit,       // 峰值回撤清仓阈值
    int     maxHoldingCalendarDays, // 时间止损(自然日) — 形态未如期展开则退出
    int     scanTopN            // 每日最多扫描的候选数(评分序前N)
) {
    public static AiguTradeParams defaults() {
        return new AiguTradeParams(5, 18, 10, 0.14, 0.08, 0.15, 0.25, 60, 50);
    }

    /** 组合级金字塔风控 — 艾古: 严格止损; 不做盈利金字塔(形态策略加仓=放大假信号伤害)。 */
    public PortfolioManager.PyramidParams pyramid() {
        return new PortfolioManager.PyramidParams(1, 0.05, 5, 0, 0.05,
            stopLoss(), trailing(), trailingExit(), 0.10);
    }
}
