package com.jujin.harness.strategy.value;

import com.jujin.harness.strategy.runtime.FactorParams;
import com.jujin.harness.strategy.runtime.FactorParams.TimingParams;
import com.jujin.harness.strategy.runtime.TimingPolicy;
import com.jujin.harness.strategy.runtime.TimingPolicy.TimingMode;

/**
 * 价值策略参数 — 自包含: 选股池10→持仓≤5, 集中持有, 确认期20天, 越跌越买。
 * 单票上限20%, 缓冲15%。默认值严格等于现状 hardcode 值。
 */
public record ValueParams(
    FactorParams factor,
    ValueTradeParams trade,
    TimingPolicy timing
) {

    /** 价值默认参数: 逆向, 指数越弱/回撤越深→可部署越多, 深熊窗口右移>25%。 */
    public static ValueParams defaults() {
        return new ValueParams(
            new FactorParams(70, 5, 0, 20, 90, TimingParams.DEFAULT),
            ValueTradeParams.defaults(),
            new TimingPolicy(TimingMode.CONTRARIAN,
                new double[]{75, 60, 45, 0}, 0.25, 0.15, new int[]{4, 5, 5})
        );
    }
}