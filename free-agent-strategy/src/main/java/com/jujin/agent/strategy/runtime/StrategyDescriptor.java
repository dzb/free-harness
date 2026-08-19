package com.jujin.agent.strategy.runtime;

import com.jujin.agent.backtest.PortfolioManager;

/**
 * 策略完整描述 — 插件向宿主暴露"如何构建一次回测运行"的全部要素。
 *
 * <p>宿主(应用层)只依赖本接口与 {@link StrategyPluginRegistry},
 * 不直接触碰任何具体策略类; 策略间的差异全部收敛在各自插件内。
 */
public interface StrategyDescriptor {

    /** 规范策略 id (与 StrategyPlugin.id 一致)。 */
    String strategyId();

    /** 默认基准指数代码。 */
    String benchmarkCode();

    /** 构建策略实例(含策略自身参数默认值)。 */
    TradingStrategy createStrategy();

    /** 单票目标上限% (镜像 InvestStyleProfile.maxPositionPct)。 */
    double singleMaxPct();

    /** 账户级机动现金缓冲%。 */
    double cashBufferPct();

    /** 逆向策略标记 (影响 PortfolioManager 加仓行为)。 */
    boolean contrarian();

    /** 组合级金字塔风控参数 (由本策略交易参数派生)。 */
    PortfolioManager.PyramidParams pyramid();

    /** 构建评分信号源 — 继承本插件的默认开关。 */
    ScoringSignalProvider createScoringProvider(TradingStrategy strategy);
}