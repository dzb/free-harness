package com.jujin.harness.strategy.runtime;
import com.jujin.harness.backtest.plugin.StrategyPluginRegistry;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;
import com.jujin.harness.strategy.policy.TradingStrategy;

import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.plugin.BacktestAssembly;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.backtest.plugin.StrategyPlugin;

/**
 * 策略完整描述 — 插件向宿主暴露"如何构建一次回测运行"的全部要素。
 *
 * <p>宿主(应用层)只依赖本接口与 {@link com.jujin.harness.backtest.plugin.StrategyPluginRegistry},
 * 不直接触碰任何具体策略类; 策略间的差异全部收敛在各自插件内。
 */
public interface StrategyProvider extends StrategyPlugin {

    /** 默认基准指数代码。 */
    @Override
    String benchmarkCode();

    /** 构建策略实例(含策略自身参数默认值)。 */
    TradingStrategy createStrategy();

    /** 单票目标上限% (镜像 InvestStyleProfile.maxPositionPct)。 */
    double singleMaxPct();

    /** 账户级机动现金缓冲%。 */
    double cashBufferPct();

    /** 逆向策略标记 (影响 BacktestPortfolio 加仓行为)。 */
    boolean contrarian();

    /** 组合级金字塔风控参数 (由本策略交易参数派生)。 */
    BacktestPortfolio.PyramidParams pyramid();

    /** 构建评分信号源 — 继承本插件的默认开关。 */
    ScoringSignalProvider createScoringProvider(TradingStrategy strategy);

    /** 标准评分回测计划: 策略 + 评分信号源 + 组合风控(含金字塔参数)。 */
    @Override
    default BacktestAssembly create(BacktestConfig config, MarketDataAccess marketData) {
        var strategy = createStrategy();
        var provider = createScoringProvider(strategy);
        var portfolio = new BacktestPortfolio(config.initialCapital(),
            singleMaxPct() / 100.0,
            cashBufferPct() / 100.0,
            contrarian(), null, pyramid());
        return new BacktestAssembly(provider, portfolio);
    }
}