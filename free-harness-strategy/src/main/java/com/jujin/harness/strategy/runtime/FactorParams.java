package com.jujin.harness.strategy.runtime;

/**
 * 因子形状参数 — 四维基础分 + 特色因子(PEG/出版延迟) + 择时客观层的形状阈值。
 *
 * <p>形状阈值（原 TechScoreUtil/TimingScoreUtil 的数值现集中于此）,
 * 默认值严格等于现状 hardcode 值(回归保护: 改动后默认行为必须与现状一致)。
 * 每策略的具体取值由该策略自己的 params 提供。
 */
public record FactorParams(
    double rsiOverbought,         // RSI 超买阈值 (>此值扣过热) 默认70
    double momentumLookbackStrong,// chg5d 强势阈值 默认5
    double liquidityFloor,        // 流动性/换手地板 (scoreLiquidity 用) 默认0
    int    scoreRefreshInterval,  // 评分刷新间隔(交易日) 动量5/GARP5(每周刷新)/价值20(基本面低频)
    int    publishLagDays,        // 基本面保守可见延迟: 报告日+此天才视为公布
    TimingParams timingParams     // 择时客观层(指数趋势/回撤/波动率) 形状阈值
) {

    /** 择时客观层: 指数趋势/回撤/波动率的评估阈值(三风格共用同一客观评估)。 */
    public record TimingParams(
        int maShort, int maMid, int maLong,    // MA 周期 默认 10/20/60
        double[] ddUpBands,   // 回撤分档(深度→加分): {0.05,+15, 0.10,+5}
        double[] ddDownBands, // 回撤分档(深度→扣分): {0.15,-10, 0.20,-20}
        double[] volBands,    // 波动率分档: {0.15,+15, 0.25,+5, 0.30,-5, 0.40,-15}
        double[] volRatioBands // 量比分档: {1.5,+8, 1.0,+3, 0.5,-3}
    ) {
        public static final TimingParams DEFAULT = new TimingParams(
            10, 20, 60,
            new double[]{0.05, 15, 0.10, 5},
            new double[]{0.15, -10, 0.20, -20},
            new double[]{0.15, 15, 0.25, 5, 0.30, -5, 0.40, -15},
            new double[]{1.5, 8, 1.0, 3, 0.5, -3}
        );
    }
}