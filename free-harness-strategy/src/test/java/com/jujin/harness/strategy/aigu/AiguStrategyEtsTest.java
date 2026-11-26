package com.jujin.harness.strategy.aigu;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    /** 弱市移动止盈：只保护盈利仓，回撤达到阈值才触发。 */
    @Test
    void regime0TrailOnlyProtectsProfitablePositions() {
        assertTrue(AiguStrategy.regime0TrailHit(0.10, 10.0, 9.50, 0.05), "恰好回撤 5% 应触发");
        assertFalse(AiguStrategy.regime0TrailHit(0.10, 10.0, 9.60, 0.05), "回撤 4% 不触发");
        assertFalse(AiguStrategy.regime0TrailHit(-0.02, 10.0, 5.0, 0.05), "亏损仓不归移动止盈管");
        assertFalse(AiguStrategy.regime0TrailHit(0.10, 10.0, 5.0, 0), "阈值 0 = 关闭");
    }

    /** Risk-budget：回撤越深，新开仓降档越多；阈值<=0 关闭对应档。 */
    @Test
    void riskBudgetScalesTiersByDrawdown() {
        assertEquals(1.0, AiguStrategy.riskBudgetScale(0.03, 0.06, 0.12, 0.5, 0.25), 1e-9);
        assertEquals(0.5, AiguStrategy.riskBudgetScale(0.06, 0.06, 0.12, 0.5, 0.25), 1e-9);
        assertEquals(0.5, AiguStrategy.riskBudgetScale(0.08, 0.06, 0.12, 0.5, 0.25), 1e-9);
        assertEquals(0.25, AiguStrategy.riskBudgetScale(0.12, 0.06, 0.12, 0.5, 0.25), 1e-9);
        assertEquals(0.25, AiguStrategy.riskBudgetScale(0.20, 0.06, 0.12, 0.5, 0.25), 1e-9);
        // 关闭 severe 档后，回撤再深也只落到 warn
        assertEquals(0.5, AiguStrategy.riskBudgetScale(0.20, 0.06, 0, 0.5, 0.25), 1e-9);
        // warn 档关闭 = 整体关闭
        assertEquals(1.0, AiguStrategy.riskBudgetScale(0.20, 0, 0, 0.5, 0.25), 1e-9);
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
