package com.jujin.harness.diagnosis.dag;

import com.jujin.freeway.flow.FlowContext;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** gate 区分"缺失"与"占位降级"（审计 6：占位文本曾计为完整，坏一半也报 100%）。 */
class CompletenessGateDegradedTest {

    @Test
    void placeholderKeysCountAsDegradedNotMissing() {
        var ctx = FlowContext.of();
        ctx.put(DiagnosisKeys.MODE, PipelineContract.MODE_LIGHT);
        ctx.put(com.jujin.harness.diagnosis.dag.PipelineContract.DEBATE_ROUNDS_KEY, 2);
        var expected = PipelineContract.prePmKeys(PipelineContract.MODE_LIGHT, 2);
        assertFalse(expected.isEmpty());
        for (String k : expected) ctx.put(k, "内容");

        new CompletenessGate().check(ctx);
        String clean = NodeOutput.output(ctx, "completeness");
        assertTrue(clean.contains("100%"), clean);
        assertFalse(clean.contains("降级"), "全量正常时不得出现降级字样");

        // 一个辩论键换成占位文案（light 无辩论轮 → 用 observer 键做占位样本）
        ctx.put(DiagnosisKeys.OBSERVER_QUALITY, "分析失败");
        new CompletenessGate().check(ctx);
        String degraded = NodeOutput.output(ctx, "completeness");
        assertTrue(degraded.contains("降级占位"), degraded);
        assertTrue(degraded.contains("1 项"), degraded);
    }
}
