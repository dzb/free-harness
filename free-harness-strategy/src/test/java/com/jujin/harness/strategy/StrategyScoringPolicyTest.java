package com.jujin.harness.strategy;

import com.jujin.harness.strategy.policy.TradingStrategy;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StrategyScoringPolicyTest {
    @Test
    void profileFallbackMatchesLegacyBuiltinCapabilities() {
        var value = StrategyScoringPolicy.forProfile(ScoringProfile.VALUE);
        assertTrue(value.excludeBse());
        assertTrue(value.applyIndustryNormalization());
        assertTrue(value.valueClassGate());
        var momentum = StrategyScoringPolicy.forProfile(ScoringProfile.MOMENTUM);
        assertFalse(momentum.excludeBse());
        assertFalse(momentum.applyIndustryNormalization());
        assertFalse(momentum.valueClassGate());
        var aigu = StrategyScoringPolicy.forProfile(ScoringProfile.AIGU);
        assertTrue(aigu.excludeBse());
        assertFalse(aigu.applyIndustryNormalization());
        var row = new FactorPanel.Row("600000", java.util.Map.of(), true, false, false,
            true, false, false, 0.0, null, "");
        assertTrue(value.panelGate().test(row), "value panel gate stays on the value row flag");
        assertFalse(momentum.panelGate().test(row));
    }

    @Test
    void strategyFactoryUsesCapabilitiesInsteadOfProfileIdGuess() {
        TradingStrategy custom = new TradingStrategy() {
            @Override public String strategyId() { return "garp"; }
            @Override public List<com.jujin.harness.backtest.execution.Order> evaluate(
                    java.time.LocalDate date, com.jujin.harness.backtest.execution.MarketSnapshot s,
                    List<com.jujin.harness.backtest.execution.Position> h, double cash,
                    List<StockScore> ranked) { return List.of(); }
            @Override public double score(StockFactors factors) { return 1.0; }
            @Override public boolean excludeBse() { return true; }
            @Override public boolean applyIndustryNormalization() { return true; }
            @Override public boolean gatesPass(List<String> fundLines) { return false; }
            @Override public boolean factorsPass(StockFactors factors) { return false; }
        };
        var p = StrategyScoringPolicy.of(custom);
        assertEquals(ScoringProfile.GARP, p.profile());
        assertTrue(p.excludeBse());
        assertTrue(p.applyIndustryNormalization());
        assertFalse(p.gatesPass().test(List.of()));
        assertFalse(p.valueClassGate(), "capability flags must not be derived from GARP id");
        assertNull(p.panelGate(), "custom strategy without panel gate capability must use cold path");
    }
}
