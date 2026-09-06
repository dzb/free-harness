package com.jujin.harness.backtest;

/**
 * Strategy extension point contributed through Freeway's extension mechanism.
 *
 * <p>The plugin owns strategy construction and its defaults. The host owns the
 * backtest clock, execution loop, portfolio accounting and metrics.
 */
public interface StrategyPlugin {

    /** Globally unique strategy id. */
    String id();

    /** Human-readable strategy name. */
    String name();

    /** Plugin implementation version. */
    default String version() { return "1"; }

    /** Default benchmark used when a caller does not override it. */
    String benchmarkCode();

    /** Create a fresh run-scoped plan. */
    BacktestPlan create(BacktestConfig config, MarketDataAccess marketData);
}
