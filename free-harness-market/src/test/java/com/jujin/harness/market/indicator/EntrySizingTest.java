package com.jujin.harness.market.indicator;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 仓位档位单一来源：60/45 阈值与 1.0/0.7/0.5 倍率。 */
class EntrySizingTest {

    @Test
    void tierBoundaries() {
        assertEquals(1.0, EntrySizing.scaleFor(60.0), 1e-9);
        assertEquals(1.0, EntrySizing.scaleFor(100.0), 1e-9);
        assertEquals(0.7, EntrySizing.scaleFor(59.999), 1e-9);
        assertEquals(0.7, EntrySizing.scaleFor(45.0), 1e-9);
        assertEquals(0.5, EntrySizing.scaleFor(44.999), 1e-9);
        assertEquals(0.5, EntrySizing.scaleFor(0.0), 1e-9);
    }

    @Test
    void minPicksConservativeTier() {
        assertEquals(0.5, EntrySizing.min(1.0, 0.5), 1e-9);
        assertEquals(0.7, EntrySizing.min(0.7, 1.0), 1e-9);
        assertEquals(1.0, EntrySizing.min(1.0, 1.0), 1e-9);
    }
}
