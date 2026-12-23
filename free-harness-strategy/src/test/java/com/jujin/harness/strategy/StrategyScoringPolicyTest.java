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
        assertNotNull(value.valueClassRejectReason());
        var momentum = StrategyScoringPolicy.forProfile(ScoringProfile.MOMENTUM);
        assertFalse(momentum.excludeBse());
        assertFalse(momentum.applyIndustryNormalization());
        assertNull(momentum.valueClassRejectReason());
        var aigu = StrategyScoringPolicy.forProfile(ScoringProfile.AIGU);
        assertTrue(aigu.excludeBse());
        assertFalse(aigu.applyIndustryNormalization());
        assertEquals(2, momentum.qualityGateHistoryQuarters(),
            "momentum goal gate reads only the newest two quarters");
        assertEquals(16, value.qualityGateHistoryQuarters());
        assertEquals(16, aigu.qualityGateHistoryQuarters());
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
        assertNull(p.valueClassRejectReason(), "capability flags must not be derived from GARP id");
        assertNull(p.panelGate(), "custom strategy without panel gate capability must use cold path");
        var factors = new StockFactors(new java.util.EnumMap<>(Factor.class));
        assertEquals(ScoringProfile.GARP.score(factors), p.score(factors),
            "ranking uses the profile's authoritative score, not a diverging strategy override");
        assertEquals(16, p.qualityGateHistoryQuarters(), "capability default stays conservative");
        var realMomentum = StrategyScoringPolicy.of(
            new com.jujin.harness.strategy.momentum.MomentumStrategy());
        assertEquals(2, realMomentum.qualityGateHistoryQuarters(),
            "built-in MomentumStrategy exposes the two-quarter window");
    }
}
