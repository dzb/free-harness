package com.jujin.harness.strategy.aigu;

import com.jujin.harness.strategy.aigu2.Aigu2Params;
import com.jujin.harness.strategy.policy.TimingPolicy;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 两个 preset 的差异必须显式、可读；默认行为不能悄悄漂移。 */
class AiguPolicyPresetTest {

    @Test
    void productionPresetKeepsLegacyAiguFlow() {
        var p = AiguPolicy.production(AiguTradeParams.defaults());
        assertEquals("aigu", p.id());
        assertFalse(p.researchFlow());
        assertTrue(p.momentumExit());
        assertTrue(p.lossPause());
        assertFalse(p.trimRetainHeld());
        assertFalse(p.rankByAiguScore());
        assertTrue(p.weakTimingHalf());
        assertFalse(p.researchExitVeto(), "aigu 不使用 aigu2 的出货运/逆击专属否决");
        assertTrue(p.segmentedTakeProfit());
        assertEquals(40, p.timingFloor(), 1e-9);
        assertEquals(5, p.minTriggeredBreadth());
        assertEquals(0, p.minSignalConfidence(), 1e-9);
        assertFalse(p.capitulationR2(), "危机 R2 例外默认关闭");
        assertEquals(20, p.capitulationBreadth());
        assertEquals(200, p.capitulationScanTopN());
        assertTrue(p.allowedRules().isEmpty(), "默认不限规则");
        assertEquals(0, p.ruleBonus(), 1e-9);
        assertEquals(50, p.params().scanTopN());
    }

    @Test
    void researchPresetKeepsAigu2Flow() {
        var p = AiguPolicy.research(Aigu2Params.defaults());
        assertEquals("aigu2", p.id());
        assertTrue(p.researchFlow());
        assertFalse(p.momentumExit());
        assertFalse(p.lossPause());
        assertTrue(p.trimRetainHeld());
        assertTrue(p.rankByAiguScore());
        assertEquals(0, p.minSignalConfidence(), 1e-9, "aigu2 默认不设置信度门槛");
    }

    @Test
    void engineUsesPresetIdAndStrategyScoreSource() {
        var timing = new TimingPolicy(
            TimingPolicy.TimingMode.NEUTRAL, new double[]{75, 50, 35, 0},
            0.25, 0.15, new int[]{4, 4, 5}, 12);
        var prod = new AiguEngine(AiguPolicy.production(AiguTradeParams.defaults()), timing, null);
        var research = new AiguEngine(AiguPolicy.research(Aigu2Params.defaults()), timing, null);
        assertEquals("aigu", prod.strategyId());
        assertEquals("aigu2", research.strategyId());
        assertTrue(prod.excludeBse());
        assertTrue(research.excludeBse());
    }
}
