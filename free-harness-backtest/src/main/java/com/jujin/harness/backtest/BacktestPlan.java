package com.jujin.harness.backtest;

/** Run-scoped strategy output supplied to the generic backtest engine. */
public record BacktestPlan(
    SignalProvider signalProvider,
    PortfolioManager portfolio
) {
    public BacktestPlan {
        if (signalProvider == null) throw new IllegalArgumentException("signalProvider required");
        if (portfolio == null) throw new IllegalArgumentException("portfolio required");
    }
}
