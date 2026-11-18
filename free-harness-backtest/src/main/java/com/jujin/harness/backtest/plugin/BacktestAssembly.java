package com.jujin.harness.backtest.plugin;
import com.jujin.harness.backtest.engine.SignalProvider;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;

/** Run-scoped strategy output supplied to the generic backtest engine. */
public record BacktestAssembly(
    SignalProvider signalProvider,
    BacktestPortfolio portfolio
) {
    public BacktestAssembly {
        if (signalProvider == null) throw new IllegalArgumentException("signalProvider required");
        if (portfolio == null) throw new IllegalArgumentException("portfolio required");
    }
}
