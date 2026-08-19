package com.jujin.agent.strategy.value;

import com.jujin.agent.strategy.runtime.FactorParams;
import com.jujin.agent.strategy.runtime.FactorParams.TimingParams;
import com.jujin.agent.strategy.runtime.TimingPolicy;
import com.jujin.agent.strategy.runtime.TimingPolicy.TimingMode;

/**
 * 价值策略参数 — 自包含: 选股池10→持仓≤5, 集中持有, 确认期20天, 越跌越买。
 * 单票上限20%, 缓冲15%。默认值严格等于现状 hardcode 值。
 */
public record ValueParams(
    double[] factorWeights,   // [tech, fund, sent, flow]
    FactorParams factor,
    ValueTradeParams trade,
    TimingPolicy timing
) {

    /** 价值默认参数: 逆向, 指数越弱/回撤越深→可部署越多, 深熊窗口右移>25%。 */
    public static ValueParams defaults() {
        return new ValueParams(
            new double[]{0.10, 0.60, 0.10, 0.20},
            new FactorParams(70, 5, 0, 20, 90, TimingParams.DEFAULT),
            ValueTradeParams.defaults(),
            new TimingPolicy(TimingMode.CONTRARIAN,
                new double[]{75, 60, 45, 0}, 0.25, 0.15, new int[]{3, 4, 5})
        );
    }
}