package com.jujin.harness.diagnosis.runner;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.runner.ReviewPolicy;
import com.jujin.harness.agent.tool.ToolLoopGuard;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.harness.diagnosis.LlmClientFake;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** LlmReviewPolicy — 三裁定路径 + fail-open（LLM 失败判误报，复核永不比无复核更激进）。 */
class LlmReviewPolicyTest {

    private static final AgentSpec SPEC =
        AgentSpec.of("ag", "A", List.of(), "目标", "标准");
    private static final List<ToolLoopGuard.Call> EVIDENCE =
        List.of(new ToolLoopGuard.Call("t1", "{\"q\":\"a\"}", "out", 1L, false, null));

    private static ToolLoopGuard.Verdict suspected() {
        return new ToolLoopGuard.Verdict(ToolLoopGuard.Kind.SUSPECTED, "滑窗内仅 1 种调用", "t1", 2);
    }

    private static LlmClient clientReturning(String body) {
        return LlmClientFake.of(body);
    }

    @Test
    void falsePositiveVerdict() {
        var p = new LlmReviewPolicy(clientReturning(
            "{\"judgment\":\"false_positive\",\"action\":\"x\"}"));
        assertTrue(p.review(suspected(), EVIDENCE, SPEC).falsePositive());
    }

    @Test
    void confirmedWithAction() {
        var p = new LlmReviewPolicy(clientReturning(
            "{\"judgment\":\"loop_confirmed\",\"action\":\"改用 deepen_data\",\"give_up\":false}"));
        var r = p.review(suspected(), EVIDENCE, SPEC);
        assertFalse(r.falsePositive());
        assertFalse(r.giveUpSubgoal());
        assertEquals("改用 deepen_data", r.correctiveAction());
    }

    @Test
    void giveUpFlagHonored() {
        var p = new LlmReviewPolicy(clientReturning(
            "{\"judgment\":\"loop_confirmed\",\"action\":\"放弃\",\"give_up\":true}"));
        assertTrue(p.review(suspected(), EVIDENCE, SPEC).giveUpSubgoal());
    }

    @Test
    void llmFailureFailsOpenToFalsePositive() {
        var p = new LlmReviewPolicy(new LlmClient() {
            @Override public com.jujin.freeway.commons.json.JsonObject chatStructured(String s, String u)
                throws IOException, InterruptedException { throw new IOException("上游 500"); }
            @Override public com.jujin.freeway.commons.json.JsonObject chatWithTools(String sp, String um,
                    java.util.List<com.jujin.harness.agent.tool.ToolDef> tools,
                    ToolExecutor executor, int maxTurns) throws IOException { throw new IOException("上游 500"); }
            @Override public com.jujin.freeway.commons.json.JsonObject chatWithToolsResume(
                    java.util.List<java.util.Map<String, Object>> messages,
                    java.util.List<com.jujin.harness.agent.tool.ToolDef> tools,
                    ToolExecutor executor, int maxTurns) throws IOException { throw new IOException("上游 500"); }
        });
        assertTrue(p.review(suspected(), EVIDENCE, SPEC).falsePositive(),
            "复核层永不比无复核层更激进");
    }

    @Test
    void unparseableResponseFailsOpen() {
        // 形状不符（无 judgment 字段）≈ 不可解析——按误报 fail-open
        var p = new LlmReviewPolicy(clientReturning("{\"foo\":\"不是预期形状\"}"));
        assertTrue(p.review(suspected(), EVIDENCE, SPEC).falsePositive());
    }
}
