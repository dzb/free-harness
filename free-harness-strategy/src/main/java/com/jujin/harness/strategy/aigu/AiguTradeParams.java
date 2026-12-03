package com.jujin.harness.strategy.aigu;

import com.jujin.harness.backtest.portfolio.BacktestPortfolio;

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
        // 槽位结构定稿: 8槽(对照实验 5槽+20.84%/6槽+23.05%/8槽+23.81%, 收益夏普双单调),
        // 首仓 14%→9%(总部署 70%→72%基本持平)。8槽回撤11.27%最优, 波段全吃、曲线最平滑。
        // 右尾依赖研究定稿(2026-11-01): 8槽→12槽、首仓9%→7%(总部署 ~72%→~84%)。
        // 动机: 样本内 41 笔清仓里 4 笔大赢家(+167/+105/+80/+59%)撑起全部收益 —
        // 增加并发槽位让收益分散到更多标的。实测(8槽→12槽):
        //   2025-01~2026-10 +51.94%→+55.98%(Sharpe 1.52→1.68, 清仓胜率 22.0%→28.8%, 178→243笔)
        //   2023 -3.24%→-2.80%(胜率 11.1%→16.7%) · 2024 -4.78%→-3.99%
        // 12/0.07 为定稿值；-Daigu.holdCount/ -Daigu.firstEntryPct 仅供后续单变量扫描。
        int slots = Integer.getInteger("aigu.holdCount", 12);
        double first = com.jujin.harness.market.CalibrationSettings.num("aigu.firstEntryPct", 0.07);
        double stop = com.jujin.harness.market.CalibrationSettings.num("aigu.stopLoss", 0.08);
        double trail = com.jujin.harness.market.CalibrationSettings.num("aigu.trailing", 0.15);
        double trailExit = com.jujin.harness.market.CalibrationSettings.num(
            "aigu.trailingExit", 0.25);
        int maxHold = com.jujin.harness.market.CalibrationSettings.intNum(
            "aigu.maxHoldingDays", 60);
        int scanTopN = Integer.getInteger("aigu.scanTopN", 50);
        return new AiguTradeParams(slots, 18, 10, first, stop, trail, trailExit, maxHold,
            scanTopN);
    }

    /** 组合级金字塔风控 — 艾古: 严格止损; 不做盈利金字塔(形态策略加仓=放大假信号伤害)。 */
    public BacktestPortfolio.PyramidParams pyramid() {
        return new BacktestPortfolio.PyramidParams(1, 0.05, 5, 0, 0.05,
            stopLoss(), trailing(), trailingExit(), 0.10,
            0.12); // 20cm 股(创业/科创)止损放宽至 -12%, 防噪音止损
    }
}
