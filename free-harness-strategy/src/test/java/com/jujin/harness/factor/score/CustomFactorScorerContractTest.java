package com.jujin.harness.factor.score;

import com.jujin.harness.strategy.Factor;
import com.jujin.harness.strategy.StockFactors;
import org.junit.jupiter.api.Test;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** DefaultCustomFactorScorer：内置+custom 权重、中性缺失、非法权重/值、contributions。 */
class CustomFactorScorerContractTest {

    private final DefaultCustomFactorScorer scorer = new DefaultCustomFactorScorer();

    private static StockFactors factors(Double momentum) {
        var m = new EnumMap<Factor, Double>(Factor.class);
        if (momentum != null) m.put(Factor.MOMENTUM, momentum);
        return new StockFactors(m);
    }

    private static CustomScoringProfile profile(Object... kv) {
        var w = new LinkedHashMap<String, Double>();
        for (int i = 0; i < kv.length; i += 2) w.put((String) kv[i], (Double) kv[i + 1]);
        return new CustomScoringProfile("p", "p", w);
    }

    @Test
    void mixesBuiltinAndCustomWeights() {
        var p = profile("momentum", 0.4, "custom:f@1", 0.6);
        var s = scorer.score(factors(80.0), Map.of("custom:f@1", 70.0), p);

        assertEquals(74.0, s.score(), 1e-9, "50 + (0.4*30+0.6*20)/1.0");
        assertEquals(1.0, s.coverage(), 1e-9);
        assertTrue(s.missing().isEmpty());
        assertEquals(12.0, s.contributions().get("momentum"), 1e-9);
        assertEquals(12.0, s.contributions().get("custom:f@1"), 1e-9);
        assertTrue(s.score() >= 0 && s.score() <= 100);
    }

    @Test
    void missingCustomUsesNeutralAndCoverage() {
        var p = profile("momentum", 0.4, "custom:f@1", 0.6);
        var s = scorer.score(factors(80.0), Map.of(), p);

        // 缺失 custom 按 50：50 + 0.4*30/1.0 = 62
        assertEquals(62.0, s.score(), 1e-9);
        assertEquals(0.4, s.coverage(), 1e-9, "可用权重/总权重");
        assertEquals(List.of("custom:f@1"), s.missing());
        assertEquals(0.0, s.contributions().get("custom:f@1"), 1e-9);
    }

    @Test
    void missingBuiltinIsAlsoNeutralAndMissing() {
        var p = profile("momentum", 1.0);
        var s = scorer.score(factors(null), Map.of(), p);
        assertEquals(50.0, s.score(), 1e-9);
        assertEquals(0.0, s.coverage(), 1e-9);
        assertEquals(List.of("momentum"), s.missing());
    }

    @Test
    void rejectsUnknownWeightAndInvalidValues() {
        assertThrows(IllegalArgumentException.class,
            () -> scorer.score(factors(80.0), Map.of(), profile("not_a_factor", 1.0)));
        assertThrows(IllegalArgumentException.class,
            () -> scorer.score(factors(80.0), Map.of("custom:f@1", 101.0),
                profile("custom:f@1", 1.0)));
        assertThrows(IllegalArgumentException.class,
            () -> scorer.score(factors(80.0), Map.of("custom:f@1", -1.0),
                profile("custom:f@1", 1.0)));
        assertThrows(IllegalArgumentException.class,
            () -> scorer.score(factors(80.0), Map.of("custom:f@1", Double.NaN),
                profile("custom:f@1", 1.0)));
    }

    @Test
    void emptyProfileIsNeutralAndNegativeWeightsInvert() {
        var empty = scorer.score(factors(80.0), Map.of(), profile());
        assertEquals(50.0, empty.score(), 1e-9);
        assertEquals(1.0, empty.coverage(), 1e-9);
        assertTrue(empty.contributions().isEmpty());

        var neg = scorer.score(factors(80.0), Map.of(), profile("momentum", -1.0));
        assertEquals(20.0, neg.score(), 1e-9, "50 - 30");
        assertEquals(-30.0, neg.contributions().get("momentum"), 1e-9);
    }

    @Test
    void scoreIsClampedTo0To100() {
        var s = scorer.score(factors(200.0), Map.of("custom:f@1", 50.0),
            profile("momentum", 1.0, "custom:f@1", 1.0));
        assertEquals(100.0, s.score(), 1e-9);
    }
}
