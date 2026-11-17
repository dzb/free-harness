package com.jujin.harness.diagnosis.dag;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** nodeProduces 生产者映射（审计 1.4：契约归生产侧单一所有）。 */
class PipelineNodeProducesTest {

    @Test
    void fixedNodes() {
        assertTrue(PipelineContract.nodeProduces("manager").contains(KEY.THESIS));
        assertTrue(PipelineContract.nodeProduces("neutral_debate").contains(KEY.NEUTRAL_NET_TILT));
        assertTrue(PipelineContract.nodeProduces("pm").contains(KEY.PM_DECISION));
        assertTrue(PipelineContract.nodeProduces("collect").contains(KEY.CODE));
    }

    @Test
    void dynamicNodesPatterns() {
        var bull1 = PipelineContract.nodeProduces(PipelineContract.debateNodeId("bull", 1));
        assertTrue(bull1.contains(KEY.debate_argument("bull", 1)), "debate_bull_1 → 辩论键");
        var risk0 = PipelineContract.nodeProduces(PipelineContract.riskRoundNodeId(0));
        assertTrue(risk0.contains(KEY.risk_position("aggressive", 0)));
        assertTrue(PipelineContract.nodeProduces(com.jujin.harness.diagnosis.prompt.RoleCatalog.ID_OBSERVER)
            .contains(KEY.summary(com.jujin.harness.diagnosis.prompt.RoleCatalog.ID_OBSERVER)));
    }

    @Test
    void unknownNodeProducesNothing() {
        assertEquals(0, PipelineContract.nodeProduces("gate_x").size());
    }
}
