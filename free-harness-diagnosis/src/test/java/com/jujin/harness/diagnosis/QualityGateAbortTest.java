package com.jujin.harness.diagnosis;

import com.jujin.freeway.flow.FlowContext;
import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import com.jujin.harness.diagnosis.dag.NodeOutput;
import com.jujin.harness.diagnosis.role.AnalystRegistry;
import com.jujin.harness.market.Market;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;

import static org.junit.jupiter.api.Assertions.*;

/** 质量门 0/7 仍继续 manager 的事故回归：硬失败过半必须当场 stop。 */
class QualityGateAbortTest {

    private static DiagnosisGraph graphWith(QualityGateService gate) throws Exception {
        var graph = new DiagnosisGraph(null, null, null, null, null, null, "value");
        Field f = DiagnosisGraph.class.getDeclaredField("qualityGateService");
        f.setAccessible(true);
        f.set(graph, gate);
        return graph;
    }

    private static FlowContext ctxWithFailing(int failing) {
        var ctx = FlowContext.of();
        ctx.put(DiagnosisKeys.CODE, "600519");
        ctx.put(DiagnosisKeys.MARKET, Market.CN);
        ctx.put(DiagnosisKeys.MODE, "full");
        int i = 0;
        for (var a : AnalystRegistry.ALL) {
            if (i++ < failing) NodeOutput.put(ctx, a.role(), "分析失败", "neutral");
            else NodeOutput.put(ctx, a.role(), "业绩稳健".repeat(100), "bullish");
        }
        return ctx;
    }

    private static String fatalError(FlowContext ctx) throws Exception {
        var m = DiagnosisGraph.class.getDeclaredMethod("fatalError", FlowContext.class);
        m.setAccessible(true);
        return (String) m.invoke(null, ctx);
    }

    @Test
    void majorityFailureStopsPipelineAndIsFatal() throws Exception {
        var graph = graphWith(new QualityGateService());
        var ctx = ctxWithFailing(QualityGateService.ABORT_THRESHOLD);
        graph.qualityGate(ctx, null);
        assertEquals(QualityGateService.ABORT_THRESHOLD,
            ctx.<Integer>getAs(DiagnosisKeys.QUALITY_FAILURE_COUNT));
        assertTrue(ctx.isStopped(), "4/7 硬失败后必须 ctx.stop()，不得再进入 manager");
        assertNotNull(ctx.getAs(DiagnosisKeys.ERROR_QUALITY_GATE));
        assertTrue(fatalError(ctx).contains("quality_gate"));
    }

    @Test
    void belowThresholdStillRunsDegraded() throws Exception {
        var graph = graphWith(new QualityGateService());
        var ctx = ctxWithFailing(QualityGateService.ABORT_THRESHOLD - 1);
        graph.qualityGate(ctx, null);
        assertEquals(3, ctx.<Integer>getAs(DiagnosisKeys.QUALITY_FAILURE_COUNT));
        assertFalse(ctx.isStopped(), "3/7 失败仍是可降级继续的软失败");
        assertNull(ctx.getAs(DiagnosisKeys.ERROR_QUALITY_GATE));
    }

    @Test
    void abortThresholdIsConfigurable() throws Exception {
        var graph = graphWith(new QualityGateService());
        Field f = DiagnosisGraph.class.getDeclaredField("qualityAbortFailures");
        f.setAccessible(true);
        f.setInt(graph, 7);
        var ctx = ctxWithFailing(QualityGateService.ABORT_THRESHOLD);
        graph.qualityGate(ctx, null);
        assertFalse(ctx.isStopped(), "阈值为 7 时 4 份失败仍可降级继续");

        f.setInt(graph, 1);
        var one = ctxWithFailing(1);
        graph.qualityGate(one, null);
        assertTrue(one.isStopped(), "阈值为 1 时单份失败即中止");
    }
}
