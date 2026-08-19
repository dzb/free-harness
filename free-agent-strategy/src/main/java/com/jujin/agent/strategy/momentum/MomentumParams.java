package com.jujin.agent.strategy.momentum;

import com.jujin.agent.strategy.runtime.FactorParams;
import com.jujin.agent.strategy.runtime.FactorParams.TimingParams;
import com.jujin.agent.strategy.runtime.TimingPolicy;
import com.jujin.agent.strategy.runtime.TimingPolicy.TimingMode;

/**
 * 动量策略参数 — 自包含: 选股池10→持仓≤5, 不设单票上限, 强票自然涨大, 去弱留强。
 *
 * <p>默认值严格等于现状 hardcode 值(回归保护: 改动后默认行为必须与现状一致)。
 * 风格参数数值镜像自 {@code InvestStyleProfile.RiskProfile} 教义。
 */
public record MomentumParams(
    double[] factorWeights,   // [tech, fund, sent, flow]
    FactorParams factor,
    MomentumTradeParams trade,
    TimingPolicy timing
) {

    /** 动量默认参数: 趋势研判(弱势空仓), 65→5, 50→3, 40→1, else→0。 */
    public static MomentumParams defaults() {
        return new MomentumParams(
            new double[]{0.28, 0.20, 0.32, 0.20},
            new FactorParams(70, 5, 0, 5, 90, TimingParams.DEFAULT),
            MomentumTradeParams.defaults(),
            new TimingPolicy(TimingMode.TREND_AWARE,
                new double[]{65, 50, 40, 0}, 0.25, 0.15, new int[]{3, 4, 5})
        );
    }
}