package com.jujin.harness.diagnosis.debate;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.harness.diagnosis.LlmClientFake;
import com.jujin.harness.diagnosis.dag.DegradedSignals;
import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import com.jujin.harness.diagnosis.dag.NodeOutput;
import com.jujin.harness.market.Market;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

/** 审计缺陷：risk 讨论全失败此前不会进入 failedNodes/degraded。 */
class DegradedRiskFailureTest {

    @Test
    void riskFailureWritesErrorKeyAndMatchesDegradedSignals() {
        var failing = new LlmClientFake(JsonUtils.parseObject("{}")) {
            @Override public JsonObject chatStructured(String s, String u) throws IOException {
                throw new IOException("request timed out");
            }
        };
        var ctx = FlowContext.of();
        ctx.put(DiagnosisKeys.CODE, "600519");
        ctx.put(DiagnosisKeys.MARKET, Market.CN);
        ctx.put(DiagnosisKeys.INVEST_STYLE_ID, "momentum");
        new DebateRisk(failing).runAllStances(0, ctx);

        assertNotNull(ctx.getAs(DiagnosisKeys.error("risk_round_0")),
            "risk 失败必须留下 error_risk_round_0（checkDegraded 的 error 路径）");
        String summary = NodeOutput.output(ctx, "risk_round_0");
        assertTrue(DegradedSignals.isDegradedText(summary), summary);
    }

    @Test
    void sharedMarkersCoverNoAnalysisAndRiskPlaceholder() {
        assertTrue(DegradedSignals.isDegradedText("无分析"));
        assertTrue(DegradedSignals.isDegradedText("风险辩论 R2 失败"));
        assertTrue(DegradedSignals.isDegradedText("bull辩论失败"));
        assertFalse(DegradedSignals.isDegradedText("基本面分析：ROE 稳健"));
        assertFalse(DegradedSignals.isDegradedText(null));
    }
}
