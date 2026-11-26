package com.jujin.harness.strategy.aigu2;

import com.jujin.harness.market.indicator.AiguAssessment;
import com.jujin.harness.market.indicator.AiguContext;
import com.jujin.harness.market.indicator.AiguSignal;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class Aigu2StrategyTest {

    @Test
    void configOnlyEnablesVetoExit() {
        var f = Aigu2Strategy.aigu2Config().filters();
        assertTrue(f.distributionVeto());
        assertTrue(f.bearishStrikeVeto());
        assertFalse(f.exitOnVeto(), "离场由策略挑选证据（出货日/空头逆击），不交给通用 exitVeto");
        assertFalse(f.shortMirror(), "空头镜像在旧 aigu 消融里伤右尾，aigu2 不开");
        assertFalse(f.exitOnShort());
        assertFalse(f.cautionOnly());
        assertFalse(f.overheadCautionOnly());
    }

    @Test
    void exitVetoOnlyAcceptsDistributionAndBearishStrike() {
        assertSame(AiguSignal.AiguRule.DISTRIBUTION_DAY,
            Aigu2Strategy.exitVeto(assessment(AiguSignal.AiguRule.DISTRIBUTION_DAY)));
        assertSame(AiguSignal.AiguRule.BEARISH_STRIKE,
            Aigu2Strategy.exitVeto(assessment(AiguSignal.AiguRule.BEARISH_STRIKE)));
        assertNull(Aigu2Strategy.exitVeto(assessment(AiguSignal.AiguRule.R1_BEARISH_CONGESTION)));
    }

    private static AiguAssessment assessment(AiguSignal.AiguRule rule) {
        var signal = new AiguSignal(rule, AiguSignal.AiguSide.BEAR, 70, 0, "test");
        return new AiguAssessment(AiguContext.empty(), List.of(), List.of(), List.of(signal),
            List.of(), List.of(), AiguAssessment.Action.NONE, 0, 0, false, "", "");
    }

    @Test
    void etsMixesRankAndConfidence() {
        assertEquals(86.0, Aigu2Strategy.composeEts(80, 90, 0.4, 0.6), 1e-9);
        assertEquals(100.0, Aigu2Strategy.composeEts(100, 0, 1.0, 0.0), 1e-9);
        assertEquals(0.0, Aigu2Strategy.composeEts(0, 0, 0.4, 0.6), 1e-9);
    }

    @Test
    void riskBudgetScalesTiersByDrawdown() {
        assertEquals(1.0, Aigu2Strategy.riskBudgetScale(0.03, 0.06, 0.12, 0.5, 0.25), 1e-9);
        assertEquals(0.5, Aigu2Strategy.riskBudgetScale(0.06, 0.06, 0.12, 0.5, 0.25), 1e-9);
        assertEquals(0.25, Aigu2Strategy.riskBudgetScale(0.12, 0.06, 0.12, 0.5, 0.25), 1e-9);
        assertEquals(1.0, Aigu2Strategy.riskBudgetScale(0.20, 0, 0, 0.5, 0.25), 1e-9);
    }

    @Test
    void paramsDefaultToRiskBudgetFriendlyConfig() {
        var p = Aigu2Params.defaults();
        assertEquals(12, p.holdCount());
        assertEquals(50, p.scanTopN());
        assertEquals(0.0, p.minSignalConfidence(), 1e-9);
    }
}
