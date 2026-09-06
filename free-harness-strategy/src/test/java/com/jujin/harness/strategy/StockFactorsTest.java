package com.jujin.harness.strategy;

import java.util.EnumMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;


class StockFactorsTest {

    @Test
    void missingFactorsDoNotDiluteAvailableWeight() {
        var values = new EnumMap<Factor, Double>(Factor.class);
        values.put(Factor.MOMENTUM, 100.0);
        var factors = StockFactors.of(values);
        var weights = Map.of(Factor.MOMENTUM, 1.0, Factor.ROE, 1.0);

        assertEquals(100.0, factors.score(weights), 0.0001);
    }
}
