package com.jujin.harness.strategy.plugin;

import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import com.jujin.harness.factor.score.CustomFactorScorer;
import com.jujin.harness.factor.score.CustomScoringProfile;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;
import com.jujin.harness.strategy.momentum.MomentumStrategy;
import com.jujin.harness.strategy.policy.TradingStrategy;
import java.util.Map;

/**
 * The single host-side builder for a strategy backtest plan. Callers provide
 * request overrides; plugin defaults and all capability flags come from the
 * StrategyProvider's TradingStrategy. No host may branch on a strategy id.
 */
public final class StrategyPlanFactory {

    private StrategyPlanFactory() {}

    public record Plan(TradingStrategy strategy, ScoringSignalProvider signalProvider,
                       BacktestPortfolio portfolio) {}

    public static Plan build(StrategyProvider descriptor, BacktestConfig config,
                             StrategyPlanOptions options) {
        var p = options.params() == null ? Map.<String, Object>of() : options.params();
        var strategy = descriptor.createStrategy();
        if (strategy instanceof MomentumStrategy ms) {
            ms.withTrailingStop(intV(p, "trailingStop", 1) != 0)
                .withReentryConfirmTradingDays(intV(p, "reentryConfirmDays", 0))
                .withBearExitConfirmTradingDays(intV(p, "bearExitConfirmDays", 3));
        }

        var provider = descriptor.createScoringProvider(strategy);
        if (options.customProfile() != null) {
            if (options.customScorer() == null || options.customPanels() == null) {
                throw new IllegalArgumentException(
                    "自定义画像评分依赖未配置（scorer/panels）: profileId="
                        + options.customProfile().id());
            }
            provider = provider.withCustomScoring(options.customProfile(), options.customScorer(),
                options.customPanels(), options.customParams());
        }
        Integer explicitHeld = intOrNull(p, "heldDailyScoring");
        if (explicitHeld != null) provider.withHeldDailyScoring(explicitHeld != 0);
        provider.withCounterStrikeBuyBack(strategy.counterStrikeBuyBack());
        Integer explicitWeekly = intOrNull(p, "weeklyTrendConfirm");
        if (explicitWeekly != null) provider.withWeeklyTrendConfirm(explicitWeekly != 0);
        if (options.warmPanels()) provider.warmPanels(config.startDate(), config.endDate());

        var base = descriptor.pyramid();
        var pyramid = new BacktestPortfolio.PyramidParams(
            intV(p, "baseLots", base.baseLots()),
            dbl(p, "addProfit", base.addProfitPct()),
            intV(p, "addInterval", base.addIntervalDays()),
            intV(p, "addMax", base.addMax()),
            dbl(p, "firstAddPct", base.firstAddPct()),
            dbl(p, "stopLoss", base.stopLossPct()),
            dbl(p, "trailing", base.trailingPct()),
            dbl(p, "trailingExit", base.trailingExitPct()),
            dbl(p, "fullExitBelow", base.trailingFullExitBelowPct()),
            dbl(p, "wideStop", base.wideStopLossPct()));
        var portfolio = new BacktestPortfolio(config.initialCapital(),
            descriptor.singleMaxPct() / 100.0,
            descriptor.cashBufferPct() / 100.0,
            descriptor.contrarian(), null, pyramid);
        return new Plan(strategy, provider, portfolio);
    }

    private static Integer intOrNull(Map<String, Object> p, String key) {
        if (p == null || !p.containsKey(key) || p.get(key) == null) return null;
        Object v = p.get(key);
        try {
            return v instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(v));
        } catch (Exception e) { return null; }
    }

    private static int intV(Map<String, Object> p, String key, int fallback) {
        Integer v = intOrNull(p, key);
        return v == null ? fallback : v;
    }

    private static double dbl(Map<String, Object> p, String key, double fallback) {
        if (p == null) return fallback;
        Object v = p.get(key);
        if (v instanceof Number n) return n.doubleValue();
        try { return v == null ? fallback : Double.parseDouble(String.valueOf(v)); }
        catch (Exception e) { return fallback; }
    }
}
