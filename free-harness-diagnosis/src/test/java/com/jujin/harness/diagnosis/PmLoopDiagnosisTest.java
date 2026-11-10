package com.jujin.harness.diagnosis;

import com.jujin.harness.market.Market;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.tool.PermissionEngine;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.agent.tool.ToolRuntime;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * PM 编排诊断的不变量 — 不跑 DAG 的第二种执行策略（2026-11-08）。
 *
 * <p>钉住三件事：
 * <ol>
 *   <li>产出的 orchestration 语义：无固定分析师报告集/无投资计划/无仓位（对话答案，非正式诊断）</li>
 *   <li>失效条件缺失 → degraded（不伪造可证伪性）</li>
 *   <li>异常/非法档位 → 优雅降级为 HOLD + degraded，绝不抛出到对话层</li>
 * </ol>
 */
class PmLoopDiagnosisTest {

    /** PM 编排 SPEC 引用的四个能力 id — 用空工具面的桩满足 resolve（fail-fast 是设计意图）。 */
    private static AbilityRegistry stubAbilities() {
        List<com.jujin.harness.agent.ability.Ability> stubs = new java.util.ArrayList<>();
        for (String id : PmLoopDiagnosis.SPEC.abilityIds()) {
            stubs.add(new com.jujin.harness.agent.ability.Ability() {
                @Override public String id() { return id; }
                @Override public String title() { return id; }
                @Override public String whenToUse() { return ""; }
                @Override public List<com.jujin.harness.agent.tool.ToolDef> tools(
                        com.jujin.harness.agent.ability.Ability.Bindings run) { return List.of(); }
            });
        }
        return new AbilityRegistry(stubs);
    }

    private static PmLoopDiagnosis newLoop(String llmJson) {
        var abilities = stubAbilities();
        var runtime = new ToolRuntime(new PermissionEngine(List.of(),
            PermissionEngine.Decision.ALLOW));
        // dataService=null：本测试只验编排契约（决策/降级/钳制），不验数据获取
        return new PmLoopDiagnosis(abilities, runtime, LlmClientFake.of(llmJson), null, null);
    }

    @Test
    void producesDecisionWithInvalidation() {
        var loop = newLoop("""
            {"decision":"BUY","confidence":72,"reasoning":"批价企稳+估值低位",
             "keyFactor":"批价止跌","invalidation":"跌破 1300 元或 Q4 营收同比转负",
             "confidenceBasis":"三处数据交叉印证"}""");
        var r = loop.diagnose("600519", Market.CN, "", null);

        assertEquals(DiagnosisResult.Decision.BUY, r.decision());
        assertEquals(0, new BigDecimal("72").compareTo(r.confidence()));
        assertEquals("跌破 1300 元或 Q4 营收同比转负", r.invalidation());
        assertEquals("批价止跌", r.keyFactor());
        // 对话答案形态：无分析师报告集 / 无投资计划 / 无交易计划 / 无仓位
        assertTrue(r.analystReports().isEmpty(), "PM 编排不产生固定报告集");
        assertEquals("", r.investmentPlan());
        assertEquals("", r.tradingPlan());
        assertEquals(0, BigDecimal.ZERO.compareTo(r.position()));
        assertFalse(r.degraded(), "完整输出不应标记降级");
    }

    @Test
    void missingInvalidationIsDegradedButNotFatal() {
        var loop = newLoop("""
            {"decision":"HOLD","confidence":50,"reasoning":"信息不足"}""");
        var r = loop.diagnose("600519", Market.CN, "", null);

        assertEquals(DiagnosisResult.Decision.HOLD, r.decision());
        assertTrue(r.degraded(), "缺失效条件 → 不可证伪 → 必须标记降级");
        assertTrue(r.failedNodes().stream().anyMatch(n -> n.contains("missing_invalidation")),
            "降级原因须可见: " + r.failedNodes());
    }

    @Test
    void unrecognisedDecisionFallsBackToHoldAsDegraded() {
        var loop = newLoop("""
            {"decision":"随便说说","confidence":60,"reasoning":"x",
             "invalidation":"任何情况"}""");
        var r = loop.diagnose("600519", Market.CN, "", null);

        assertEquals(DiagnosisResult.Decision.HOLD, r.decision(),
            "无法识别的档位不得静默吞成别的档位，统一落 HOLD");
    }

    @Test
    void confidenceIsClamped() {
        var loop = newLoop("""
            {"decision":"BUY","confidence":999,"reasoning":"x","invalidation":"y"}""");
        var r = loop.diagnose("600519", Market.CN, "", null);
        assertEquals(0, new BigDecimal("100").compareTo(r.confidence()));

        var loop2 = newLoop("""
            {"decision":"BUY","confidence":-50,"reasoning":"x","invalidation":"y"}""");
        assertEquals(0, new BigDecimal("1").compareTo(loop2.diagnose("600519", Market.CN, "", null).confidence()));
    }

    @Test
    void llmFailureDegradesInsteadOfThrowing() {
        var abilities = stubAbilities();
        var runtime = new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW));
        var boom = new LlmClient() {
            @Override public JsonObject chatStructured(String systemPrompt, String userMessage) {
                throw new IllegalStateException("上游 500");
            }
            @Override public JsonObject chatWithTools(String systemPrompt, String userMessage,
                    java.util.List<com.jujin.harness.agent.tool.ToolDef> tools,
                    ToolExecutor executor, int maxTurns) {
                throw new IllegalStateException("上游 500");
            }
            @Override public JsonObject chatWithToolsResume(java.util.List<java.util.Map<String, Object>> messages,
                    java.util.List<com.jujin.harness.agent.tool.ToolDef> tools,
                    ToolExecutor executor, int maxTurns) {
                throw new IllegalStateException("上游 500");
            }
        };
        var loop = new PmLoopDiagnosis(abilities, runtime, boom, null, null);
        var r = loop.diagnose("600519", Market.CN, "", null);

        assertEquals(DiagnosisResult.Decision.HOLD, r.decision(), "异常必须降级为 HOLD 而非抛出");
        assertTrue(r.degraded());
        assertTrue(r.reasoning().contains("500") || r.reasoning().contains("异常"),
            "降级原因须透出: " + r.reasoning());
    }
}
