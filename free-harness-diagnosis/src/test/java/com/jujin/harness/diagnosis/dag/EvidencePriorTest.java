package com.jujin.harness.diagnosis.dag;

import com.jujin.harness.diagnosis.AnalystRegistry;
import com.jujin.harness.diagnosis.InvestStyleProfile;
import com.jujin.freeway.flow.FlowContext;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** G1/G5: 先验表算术与注入 PM 的关键行为。 */
class EvidencePriorTest {

    private static FlowContext ctxWithTwoBullishRoles() {
        var ctx = FlowContext.of();
        ctx.put(KEY.INVEST_STYLE_CTX, InvestStyleProfile.of("value").toContext());
        var first = AnalystRegistry.ALL.get(0).role();
        var second = AnalystRegistry.ALL.get(1).role();
        ctx.put(KEY.sentiment(first), "bullish");
        ctx.put(KEY.summary(first), "报告A");
        ctx.put(KEY.confidence(first), 80);
        ctx.put(KEY.sentiment(second), "bullish");
        ctx.put(KEY.summary(second), "报告B");
        ctx.put(KEY.confidence(second), 60);
        return ctx;
    }

    @Test void buildsDirectionalPriorAndStoresNet() {
        var ctx = ctxWithTwoBullishRoles();
        var section = EvidencePrior.build(ctx);
        assertTrue(section.contains("方向净分"), section);
        assertTrue(section.contains("看多优势"), section);
        var net = ctx.<Double>getAs(EvidencePrior.NET_KEY);
        assertNotNull(net);
        assertTrue(net > 0.3, "两份看多报告应产生显著正净分: " + net);
        assertTrue(section.contains("裁决权在你"), "必须保留 PM 对先验的否决出口");
    }

    @Test void arithmeticRiskReward() {
        var ctx = FlowContext.of();
        ctx.put(KEY.LLM_PLAN_ENTRY_RANGE, "12.50-13.00");
        ctx.put(KEY.LLM_PLAN_STOP_LOSS, "12.00");
        ctx.put(KEY.LLM_PLAN_TARGET, "14.50");
        Double rr = EvidencePrior.arithmeticRR(ctx);
        assertNotNull(rr);
        // entry=12.75, risk=0.75, reward=1.75 → 2.333
        assertEquals(2.333, rr, 0.01);
    }

    @Test void incoherentPlanYieldsNoRR() {
        var ctx = FlowContext.of();
        ctx.put(KEY.LLM_PLAN_ENTRY_RANGE, "12.50-13.00");
        ctx.put(KEY.LLM_PLAN_STOP_LOSS, "13.20");   // stop above entry — 逻辑不通
        ctx.put(KEY.LLM_PLAN_TARGET, "14.50");
        assertNull(EvidencePrior.arithmeticRR(ctx));
    }

    @Test void emptyContextProducesNoPrior() {
        var ctx = FlowContext.of();
        assertEquals("", EvidencePrior.build(ctx));
    }
}
