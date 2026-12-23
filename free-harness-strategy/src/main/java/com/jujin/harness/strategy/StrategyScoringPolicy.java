package com.jujin.harness.strategy;

import com.jujin.harness.strategy.policy.TradingStrategy;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;

/**
 * One strategy's scoring capabilities, detached from ScoringProfile/strategy-id
 * guesses. Built-in providers use {@link #of(TradingStrategy)}; legacy call sites
 * that still only know a ScoringProfile use {@link #forProfile(ScoringProfile)}.
 */
public record StrategyScoringPolicy(
        ScoringProfile profile,
        boolean excludeBse,
        boolean applyIndustryNormalization,
        boolean valueClassGate,
        Predicate<List<String>> gatesPass,
        Predicate<StockFactors> factorsPass,
        ToDoubleFunction<StockFactors> score,
        Predicate<FactorPanel.Row> panelGate) {

    public static StrategyScoringPolicy of(TradingStrategy strategy) {
        var p = ScoringProfile.require(strategy.strategyId());
        return new StrategyScoringPolicy(p, strategy.excludeBse(),
            strategy.applyIndustryNormalization(), p == ScoringProfile.VALUE,
            strategy::gatesPass, strategy::factorsPass, strategy::score,
            strategy.panelGate());
    }

    /** Compatibility for call sites/tests that only have a profile; behavior matches old built-ins. */
    public static StrategyScoringPolicy forProfile(ScoringProfile p) {
        Predicate<List<String>> gates = switch (p) {
            case VALUE, GARP -> GateRules::valueQualityPass;
            case MOMENTUM, AIGU -> GateRules::momentumQualityPass;
        };
        Predicate<StockFactors> factors = p == ScoringProfile.VALUE
            ? GateRules::valueClassPass : f -> true;
        return new StrategyScoringPolicy(p,
            p == ScoringProfile.VALUE || p == ScoringProfile.AIGU,
            p == ScoringProfile.VALUE, p == ScoringProfile.VALUE,
            gates, factors, p::score, switch (p) {
                case VALUE, GARP -> FactorPanel.Row::valueGatePass;
                case MOMENTUM, AIGU -> FactorPanel.Row::momentumGatePass;
            });
    }
}
