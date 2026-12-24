package com.jujin.harness.diagnosis;

import com.jujin.harness.market.Market;
import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.tool.PermissionEngine;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.agent.tool.ToolRuntime;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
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
        return new PmLoopDiagnosis(abilities, runtime, LlmClientFake.of(llmJson), null, null,
            new com.jujin.harness.agent.runner.LenientReviewPolicy());
    }

    @Test
    void producesDecisionWithInvalidation() {
        var loop = newLoop("""
            {"decision":"BUY","confidence":72,"position":15,"reasoning":"批价企稳+估值低位",
             "keyFactor":"批价止跌","invalidation":"跌破 1300 元或 Q4 营收同比转负",
             "confidenceBasis":"三处数据交叉印证",
             "assumptions":["Q4 营收不下滑","批价维持 1300 以上"],
             "plan":"1300-1350 分两批建仓，止损 1250，目标 1600，持仓 1-2 月"}""");
        var r = loop.diagnose("600519", Market.CN, "", null);

        assertEquals(DiagnosisResult.Decision.BUY, r.decision());
        assertEquals(0, new BigDecimal("72").compareTo(r.confidence()));
        assertEquals("跌破 1300 元或 Q4 营收同比转负", r.invalidation());
        assertEquals("批价止跌", r.keyFactor());
        assertTrue(r.analystReports().isEmpty(), "PM 编排不产生固定报告集");
        assertEquals("", r.tradingPlan(), "trader 专属字段，PM loop 不产出");
        // 2026-11-16 完整性对齐：plan/assumptions/position 与 DAG PM 输出一致
        assertTrue(r.investmentPlan().contains("1300-1350"), "应解析 plan");
        assertTrue(r.assumptions().contains("Q4 营收不下滑"), "应解析 assumptions");
        assertEquals(0, new BigDecimal("15").compareTo(r.position()));
        assertFalse(r.degraded(), "完整输出不应标记降级: " + r.failedNodes());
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
        };
        var loop = new PmLoopDiagnosis(abilities, runtime, boom, null, null,
            new com.jujin.harness.agent.runner.LenientReviewPolicy());
        var r = loop.diagnose("600519", Market.CN, "", null);

        assertEquals(DiagnosisResult.Decision.HOLD, r.decision(), "异常必须降级为 HOLD 而非抛出");
        assertTrue(r.degraded());
        assertTrue(r.reasoning().contains("500") || r.reasoning().contains("异常"),
            "降级原因须透出: " + r.reasoning());
    }

    @Test
    void incompleteOutputFlagsSpecificMissingKeys() {
        // 缺 plan/assumptions，且 BUY 无 position → 三项都登记为降级原因
        var loop = newLoop("""
            {"decision":"BUY","confidence":70,"reasoning":"x",
             "invalidation":"跌破 10 元"}""");
        var r = loop.diagnose("600519", Market.CN, "", null);
        assertTrue(r.degraded());
        assertTrue(r.failedNodes().contains("pm_loop:missing_plan"), "缺 plan: " + r.failedNodes());
        assertTrue(r.failedNodes().contains("pm_loop:missing_assumptions"),
            "缺 assumptions: " + r.failedNodes());
        assertTrue(r.failedNodes().contains("pm_loop:missing_position"),
            "BUY 无仓位: " + r.failedNodes());
    }

    // ── 自述交叉校验（2026-11-17 根治：模型可能无视账本仍在自述里编造工具失败）──

    private static com.jujin.harness.agent.runner.AgentRunner.ToolUse use(
            String tool, com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status st) {
        return new com.jujin.harness.agent.runner.AgentRunner.ToolUse(
            tool, "{}", "结果", 10, st);
    }

    @Test
    void selfReportClaimingFailureContradictedByLedgerIsCorrected() {
        // 真实事故形态：4 次 ask_analyst 全成功，模型却说"三次均报错"
        var trace = java.util.List.of(
            use("ask_analyst", com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status.OK),
            use("ask_analyst", com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status.OK),
            use("get_quote", com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status.OK));
        String correction = PmLoopDiagnosis.crossCheckSelfReport(
            "扣分项是 ask_analyst 三次均报错无法交叉验证资金面", trace);
        assertFalse(correction.isBlank(), "自述与账本矛盾时必须给出更正");
        assertTrue(correction.contains("以账本为准"), correction);
        assertTrue(correction.contains("ask_analyst 实际成功 2/共 2"), correction);
    }

    @Test
    void genuineFailuresAreNotCorrected() {
        var trace = java.util.List.of(
            use("ask_analyst", com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status.FAILED),
            use("get_quote", com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status.OK));
        assertEquals("", PmLoopDiagnosis.crossCheckSelfReport(
            "ask_analyst 报错，无法交叉验证", trace),
            "账本确有失败时不得更正模型（模型说对了）");
    }

    @Test
    void selfReportWithoutFailureClaimNeedsNoCorrection() {
        var trace = java.util.List.of(
            use("get_quote", com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status.OK));
        assertEquals("", PmLoopDiagnosis.crossCheckSelfReport(
            "证据链完整，估值分位与三季报均已核验", trace));
        assertEquals("", PmLoopDiagnosis.crossCheckSelfReport("", trace));
        assertEquals("", PmLoopDiagnosis.crossCheckSelfReport("报错了", java.util.List.of()));
    }

    @Test
    void partialSuccessClaimedAsTotalFailureIsCorrected() {
        // 真实事故形态（2026-11-17 第二次）：6 次 ask_analyst —— 3 次成功、
        // 3 次撞 MAX_ASKS 预算被拒，模型自述"6次分析师问询全部失败"
        var ok = com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status.OK;
        var failed = com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status.FAILED;
        var trace = java.util.List.of(
            use("ask_analyst", ok), use("ask_analyst", ok), use("ask_analyst", ok),
            use("ask_analyst", failed), use("ask_analyst", failed), use("ask_analyst", failed),
            use("get_quote", ok));
        String correction = PmLoopDiagnosis.crossCheckSelfReport(
            "三个降级因素——6次分析师问询全部失败无独立复核", trace);
        assertFalse(correction.isBlank(), "部分成功被说成全部失败时必须更正");
        assertTrue(correction.contains("ask_analyst 实际成功 3/共 6"), correction);
    }

    @Test
    void toolNotMentionedInReportIsNotCorrected() {
        // 工具在自述里没被提及 → 不臆测（避免误伤）
        var trace = java.util.List.of(
            use("get_quote", com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status.OK),
            use("search_news", com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status.FAILED));
        assertEquals("", PmLoopDiagnosis.crossCheckSelfReport(
            "search_news 失败导致新闻面证据缺失", trace),
            "账本确有该工具失败时不得更正");
    }

    private static LlmClient capturingLlm(String answer,
                                          AtomicReference<List<Map<String, Object>>> captured) {
        var base = LlmClientFake.of(answer);
        return new LlmClient() {
            @Override public JsonObject chatStructured(String systemPrompt, String userMessage)
                    throws java.io.IOException, InterruptedException {
                return base.chatStructured(systemPrompt, userMessage);
            }
            @Override public JsonObject chatWithTools(String systemPrompt, String userMessage,
                    List<com.jujin.harness.agent.tool.ToolDef> tools,
                    ToolExecutor executor, int maxTurns)
                    throws java.io.IOException, InterruptedException {
                return base.chatWithTools(systemPrompt, userMessage, tools, executor, maxTurns);
            }
            @Override public LlmClient.TurnReply chatTurn(List<Map<String, Object>> messages,
                    List<com.jujin.harness.agent.tool.ToolDef> tools) {
                captured.set(List.copyOf(messages));
                return new LlmClient.TurnReply(answer, List.of(), null);
            }
        };
    }

    private static String contentForRole(List<Map<String, Object>> messages, String role) {
        return messages.stream().filter(m -> role.equals(m.get("role")))
            .map(m -> String.valueOf(m.get("content")))
            .collect(java.util.stream.Collectors.joining("\n"));
    }

    @Test
    void evidencePackIsInjectedIntoFirstUserMessageNotSystemPrompt() {
        var evidence = new com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack(
            com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack.SCHEMA_VERSION,
            "600519", "2026-12-23", "value", "snap-loop", 78.5, 0.86,
            Map.of("fundamental", 81.0), Map.of("ROE", 3.2), List.of("PE"),
            "2026-12-23T01:00:00Z", List.of("low-coverage"));
        var captured = new AtomicReference<List<Map<String, Object>>>();
        var answer = """
            {"decision":"BUY","confidence":72,"position":15,"reasoning":"证据支持",
             "invalidation":"跌破 1300 元","assumptions":["Q4 营收不下滑"],"plan":"分批"}""";
        var loop = new PmLoopDiagnosis(stubAbilities(),
            new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW)),
            capturingLlm(answer, captured), null, null,
            new com.jujin.harness.agent.runner.LenientReviewPolicy());
        loop.diagnose("600519", Market.CN, "", null, null, null, null, null, evidence);

        var messages = captured.get();
        var user = contentForRole(messages, "user");
        var system = contentForRole(messages, "system");
        assertTrue(user.contains("宿主预计算证据"), user);
        assertTrue(user.contains("asOf=2026-12-23"), user);
        assertTrue(user.contains("综合分=78.50"), user);
        assertTrue(user.contains("缺失因子: PE"), user);
        assertTrue(user.contains("证据质量标记: low-coverage"), user);
        assertFalse(system.contains("宿主预计算证据"), "dynamic evidence must stay out of the stable system prefix");

        var captured2 = new AtomicReference<List<Map<String, Object>>>();
        var loop2 = new PmLoopDiagnosis(stubAbilities(),
            new ToolRuntime(new PermissionEngine(List.of(), PermissionEngine.Decision.ALLOW)),
            capturingLlm(answer, captured2), null, null,
            new com.jujin.harness.agent.runner.LenientReviewPolicy());
        loop2.diagnose("600519", Market.CN, "", null);
        assertFalse(contentForRole(captured2.get(), "user").contains("宿主预计算证据"),
            "null evidence keeps the old prompt unchanged");
    }

}
