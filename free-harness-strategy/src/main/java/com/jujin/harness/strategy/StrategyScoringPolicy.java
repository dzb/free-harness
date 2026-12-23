package com.jujin.harness.strategy;

import com.jujin.harness.strategy.policy.TradingStrategy;
import java.util.List;
import java.util.function.Predicate;

/**
 * One strategy's scoring capabilities, detached from ScoringProfile/strategy-id
 * guesses. Built-in providers use {@link #of(TradingStrategy)}; legacy call sites
 * that still only know a ScoringProfile use {@link #forProfile(ScoringProfile)}.
 */
public record StrategyScoringPolicy(
        ScoringProfile profile,
        boolean excludeBse,
        boolean applyIndustryNormalization,
        Predicate<List<String>> gatesPass,
        Predicate<StockFactors> factorsPass,
        java.util.function.Function<StockFactors, GateRules.ValueClassReject> valueClassRejectReason,
        Predicate<FactorPanel.Row> panelGate,
        int qualityGateHistoryQuarters) {

    /** Canonical score = ScoringProfile's definition; every ranking path uses this. */
    public double score(StockFactors factors) { return profile.score(factors); }

    public static StrategyScoringPolicy of(TradingStrategy strategy) {
        var p = ScoringProfile.require(strategy.strategyId());
        return new StrategyScoringPolicy(p, strategy.excludeBse(),
            strategy.applyIndustryNormalization(),
            strategy::gatesPass, strategy::factorsPass, strategy.valueClassRejectReason(),
            strategy.panelGate(), strategy.qualityGateHistoryQuarters());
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
            p == ScoringProfile.VALUE,
            gates, factors, p == ScoringProfile.VALUE ? GateRules::valueClassRejectReason : null,
            switch (p) {
                case VALUE, GARP -> FactorPanel.Row::valueGatePass;
                case MOMENTUM, AIGU -> FactorPanel.Row::momentumGatePass;
            }, p == ScoringProfile.MOMENTUM ? 2 : 16);
    }
}
