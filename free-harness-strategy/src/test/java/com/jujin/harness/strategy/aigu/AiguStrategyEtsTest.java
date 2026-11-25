package com.jujin.harness.strategy.aigu;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 入场时机评分：默认权重 0.4/0.6，权重可替换且不做归一化。 */
class AiguStrategyEtsTest {

    @Test
    void defaultWeightsComposeRankAndConfidence() {
        double ets = AiguStrategy.composeEts(80, 90,
            AiguStrategy.ETS_RANK_WEIGHT_DEFAULT, AiguStrategy.ETS_CONFIDENCE_WEIGHT_DEFAULT);
        assertEquals(86.0, ets, 1e-9);
    }

    @Test
    void defaultWeightsSumToOne() {
        assertEquals(1.0,
            AiguStrategy.ETS_RANK_WEIGHT_DEFAULT + AiguStrategy.ETS_CONFIDENCE_WEIGHT_DEFAULT,
            1e-9);
    }

    @Test
    void customWeightsAreUsedVerbatim() {
        assertEquals(100.0, AiguStrategy.composeEts(100, 0, 1.0, 0.0), 1e-9);
        assertEquals(0.0, AiguStrategy.composeEts(100, 0, 0.0, 0.0), 1e-9);
    }

    /** 弱择时首仓减半：仅在 0 < timing < 阈值时 0.5；阈值 <=0 关闭。 */
    @Test
    void weakTimingScaleHalvesOnlyInBand() {
        assertEquals(0.5, AiguStrategy.weakTimingScale(45, 50), 1e-9);
        assertEquals(1.0, AiguStrategy.weakTimingScale(50, 50), 1e-9);
        assertEquals(1.0, AiguStrategy.weakTimingScale(80, 50), 1e-9);
        assertEquals(1.0, AiguStrategy.weakTimingScale(45, 0), 1e-9);
        assertEquals(0.5, AiguStrategy.weakTimingScale(39.9, 40), 1e-9);
    }
}
