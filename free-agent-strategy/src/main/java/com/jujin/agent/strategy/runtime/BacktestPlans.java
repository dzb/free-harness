package com.jujin.agent.strategy.runtime;

import com.jujin.agent.backtest.BacktestConfig;
import com.jujin.agent.backtest.BacktestPlan;
import com.jujin.agent.backtest.PortfolioManager;

/**
 * 回测计划装配器 — 从 {@link StrategyDescriptor} 一键构建一次标准评分回测运行,
 * 消除各插件 create() 中的重复样板。
 */
public final class BacktestPlans {

    private BacktestPlans() {}

    /** 标准评分回测: 策略 + 评分信号源 + 组合风控(含金字塔参数)。 */
    public static BacktestPlan scored(BacktestConfig config, StrategyDescriptor descriptor) {
        var strategy = descriptor.createStrategy();
        var provider = descriptor.createScoringProvider(strategy);
        var portfolio = new PortfolioManager(config.initialCapital(),
            descriptor.singleMaxPct() / 100.0,
            descriptor.cashBufferPct() / 100.0,
            descriptor.contrarian(), null, descriptor.pyramid());
        return new BacktestPlan(provider, portfolio);
    }
}