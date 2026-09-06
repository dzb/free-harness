package com.jujin.harness.strategy;

import java.time.LocalDate;
import java.util.EnumMap;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertTrue;


class FactorCacheTest {

    @Test
    void publishLagIsPartOfCacheIdentity() {
        var cache = FactorCache.GLOBAL;
        cache.clear();
        try {
            var values = new EnumMap<Factor, Double>(Factor.class);
            values.put(Factor.MOMENTUM, 80.0);
            var factors = StockFactors.of(values);
            var date = LocalDate.of(2026, 8, 17);
            cache.put("600519", date, 0, factors);

            assertTrue(cache.get("600519", date, 0).isPresent());
            assertTrue(cache.get("600519", date, 90).isEmpty());
        } finally {
            cache.clear();
        }
    }
}
