package com.jujin.agent.strategy.garp;

import com.jujin.agent.strategy.runtime.FactorParams;
import com.jujin.agent.strategy.runtime.FactorParams.TimingParams;
import com.jujin.agent.strategy.runtime.TimingPolicy;
import com.jujin.agent.strategy.runtime.TimingPolicy.TimingMode;

/**
 * GARP 策略参数 — 自包含: 选股池10→持仓≤5, 确认期15天, 1.5月审视, 单票上限15%。
 * 默认值严格等于现状 hardcode 值。
 */
public record GarpParams(
    double[] factorWeights,   // [tech, fund, sent, flow]
    FactorParams factor,
    GarpTradeParams trade,
    TimingPolicy timing
) {

    /** GARP 默认参数: 中性, 保底3只分散, 强势5只 (65/35→5/3, floor=3)。 */
    public static GarpParams defaults() {
        return new GarpParams(
            new double[]{0.30, 0.40, 0.15, 0.15},
            new FactorParams(70, 5, 0, 5, 90, TimingParams.DEFAULT),
            GarpTradeParams.defaults(),
            new TimingPolicy(TimingMode.NEUTRAL,
                new double[]{65, 35, 20, 3}, 0.25, 0.15, new int[]{3, 4, 5})
        );
    }
}