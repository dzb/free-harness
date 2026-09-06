package com.jujin.harness.strategy.value;

import com.jujin.harness.backtest.PortfolioManager;

/**
 * 价值交易参数 V2 — 月K大趋势状态机 + 阶梯补仓 + aigu 右侧加仓 + 2周重评调仓。
 *
 * <p>质量门槛收紧后回撤显著下降, 首仓提高到目标仓位100%,
 * 避免在有效价值机会出现时长期持有过多现金。
 */
public record ValueTradeParams(
    int     holdCount,          // 实际持仓数
    double  singleMaxPct,       // 单票目标上限% (镜像 RiskProfile.maxPositionPct)
    double  cashBufferPct,      // 账户级机动现金缓冲%
    double  firstEntryRatio,    // 首仓占目标比例 (买入慢)
    double  takeProfit,         // 价格止盈
    double  scoreFloor,         // 价值评分破位 (基本面恶化阈值)
    // —— 逆向加仓侧 ——
    double  addScoreMin,        // 右侧加仓/建仓前提: valueScore 最低分
    int     entryValueMin,      // 入场门控: valueScore 最低分
    int     entryFundMin,       // 入场门控: fundamentalScore 最低分
    // —— 月K大趋势状态机 ——
    int     waitMaxHold,        // 空仓态(WAIT): 目标持仓数上限
    int     probeMaxHold,       // 试探态(PROBE): 目标持仓数上限
    double  waitEntrySize,      // 空仓态: 首仓大小乘数 (0.5×=5%净值试探)
    double  probeEntrySize,     // 试探态: 首仓大小乘数
    // —— 阶梯补仓 (每跌10%补一档, 前提门+观察期) ——
    double  ladderDrop,         // 每档跌幅 (0.10=每跌10%补一档)
    int     ladderSteps,        // 阶梯档数 (3档: -10%/-20%/-30%)
    double  ladderRatio,        // 每档补仓量 = 单票上限 × 该比例 (基础档)
    double  ladderRatioStep,    // 每增一档补仓量递增比例
    double  ladderScoreMin,     // 补仓前提门: valueScore 最低分
    double  ladderFundMin,      // 补仓前提门: fundamentalScore 最低分
    int     ladderObserveTradingDays,  // 底仓观察期(交易日): 观察期后才可补仓
    int     ladderMinGapTradingDays,   // 两档补仓最小间隔(交易日)
    // —— aigu 双确认右侧加仓 ——
    double  rightStageFloor,    // 右侧加仓前提: roadmapStage ≥ 此值 (60=洗盘/主升)
    double  rightAddRatio,      // 右侧加仓量 = 单票上限 × 该比例
    // —— 2周重评调仓 ——
    int     reviewTradingDays,  // 重评周期(交易日, 20≈1个月)
    double  reviewDropScore,    // 重评: valueScore 低于此值 → 卖出
    int     reviewRankCut,      // 重评: 排名跌出前 N → 卖出
    int     reviewMaxSells,     // 单次重评最多卖出数
    boolean noHardStop          // 无硬止损 (逆向策略)
) {
    public static ValueTradeParams defaults() {
        return new ValueTradeParams(5, 20, 15, 1.0, 0.80, 40,
            65, 55, 40,
            2, 3, 0.8, 1.0,
            0.15, 2, 0.15, 0.05, 55, 55, 15, 5,
            60, 0.10,
            20, 50, 40, 1,
            true);
    }

    /** 组合级金字塔风控 — 价值: 越跌越买, 无硬止损, 峰值回撤30%兜底。 */
    public PortfolioManager.PyramidParams pyramid() {
        return new PortfolioManager.PyramidParams(1, 1.0, 5, 4, 0.001,
            1.0, 0.30, 0.35, 0.0);
    }
}