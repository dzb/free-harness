package com.jujin.harness.strategy.value;

import com.jujin.harness.backtest.portfolio.BacktestPortfolio;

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
        // 门禁复核定稿(2026-11-01): 入场价值门 55→45。实测依据:
        //   2026-10-30 全市场 valueScore 最高仅 58.2、≥55 的只有 7 只(5533 中 0.13%) —
        //   绝对 55 门把策略饿成空仓(22 个月 43 笔, 平均部署 ~20%)。
        //   放宽后 2025-01~2026-10: -5.05%→+3.83%, 清仓胜率 50%→80%, 交易 43→50(回撤 17.4%→20.2%)。
        //   注意: 该门只在分数压缩的近期 regime 才卡人 — 2023/2024 基线本就成交 24/32 笔,
        //   放宽后 2023 -16.26%→-16.81%、2024 -8.56%→-9.84%(基准 -10.37%/+12.20%)。
        //   即: 放宽门禁不构成收益来源 — 价值策略在 2023-2024 无边际, 仅 2025-2026 勉强跟上基准。
        //   -Dvalue.entryValueMin / -Dvalue.entryFundMin 仍可覆盖做单变量扫描。
        int entryValue = Integer.getInteger("value.entryValueMin", 45);
        int entryFund = Integer.getInteger("value.entryFundMin", 40);
        return new ValueTradeParams(5, 20, 15, 1.0, 0.80, 40,
            65, entryValue, entryFund,
            2, 3, 0.8, 1.0,
            0.15, 2, 0.15, 0.05, 55, 55, 15, 5,
            60, 0.10,
            20, 50, 40, 1,
            true);
    }

    /** 组合级金字塔风控 — 价值: 越跌越买, 无硬止损, 峰值回撤30%兜底。 */
    public BacktestPortfolio.PyramidParams pyramid() {
        return new BacktestPortfolio.PyramidParams(1, 1.0, 5, 4, 0.001,
            1.0, 0.30, 0.35, 0.0);
    }
}