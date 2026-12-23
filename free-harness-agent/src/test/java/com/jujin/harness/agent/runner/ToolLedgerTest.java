package com.jujin.harness.agent.runner;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 执行账本与结果状态判定（2026-11-17 根治模型自述失真）。
 *
 * <p>背景事故：quick 诊断中 PM 在 confidenceBasis 里声称"ask_analyst 三次均报错
 * 无法交叉验证"，而 toolsUsed 日志与 token 记录证明 4 次调用全部成功——模型对自身
 * 执行的记忆不可靠，且据此自我降级置信度。本测试钉住代码侧的权威判定与账本渲染。
 */
class ToolLedgerTest {

    private static AgentRunner.ToolUse ok(String tool) {
        return new AgentRunner.ToolUse(tool, "{}", "正常结果", 10,
            AgentRunner.ToolUse.Status.OK);
    }

    private static AgentRunner.ToolUse failed(String tool, String out) {
        return new AgentRunner.ToolUse(tool, "{}", out, 10,
            AgentRunner.classifyOutcome(out, 10, AgentRunner.RunBudget.of(10)));
    }

    @Test
    void classifyOutcomeRecognizesFailureFamilies() {
        var budget = AgentRunner.RunBudget.of(10);
        assertEquals(AgentRunner.ToolUse.Status.EMPTY,
            AgentRunner.classifyOutcome("", 5, budget));
        assertEquals(AgentRunner.ToolUse.Status.EMPTY,
            AgentRunner.classifyOutcome("   ", 5, budget));
        assertEquals(AgentRunner.ToolUse.Status.TIMEOUT,
            AgentRunner.classifyOutcome("工具执行超时（15000ms）— 请改用其他数据源", 15000, budget));
        assertEquals(AgentRunner.ToolUse.Status.FAILED,
            AgentRunner.classifyOutcome("Error: connection reset", 5, budget));
        assertEquals(AgentRunner.ToolUse.Status.FAILED,
            AgentRunner.classifyOutcome("参数缺失", 5, budget));
        assertEquals(AgentRunner.ToolUse.Status.FAILED,
            AgentRunner.classifyOutcome("行情服务不可用", 5, budget));
        assertEquals(AgentRunner.ToolUse.Status.OK,
            AgentRunner.classifyOutcome("000538 云南白药\n现价: 56.29", 5, budget));
    }

    @Test
    void structuredOutcomeIgnoresBusinessWording() {
        var budget = AgentRunner.RunBudget.of(10);
        var unknownAnalyst = com.jujin.harness.agent.tool.ToolReply.error(
            "未知分析师维度: ghost（可选: ...）",
            com.jujin.harness.agent.tool.ToolErrorKind.INVALID_ARGUMENT);
        assertEquals(AgentRunner.ToolUse.Status.FAILED,
            AgentRunner.classifyOutcome(unknownAnalyst, unknownAnalyst.text(), 5, budget));
        var budgetOut = com.jujin.harness.agent.tool.ToolReply.error(
            "追问预算已用完 — 请基于已有信息综合并直接给出结论",
            com.jujin.harness.agent.tool.ToolErrorKind.OTHER);
        assertEquals(AgentRunner.ToolUse.Status.FAILED,
            AgentRunner.classifyOutcome(budgetOut, budgetOut.text(), 5, budget));
        var missing = com.jujin.harness.agent.tool.ToolReply.error(
            "code 与 name 参数均必需",
            com.jujin.harness.agent.tool.ToolErrorKind.MISSING_ARGUMENT);
        assertEquals(AgentRunner.ToolUse.Status.FAILED,
            AgentRunner.classifyOutcome(missing, missing.text(), 5, budget));
        var success = com.jujin.harness.agent.tool.ToolReply.ok(
            "返回说明里出现 不可用/未知分析师 字样，但显式状态是成功");
        assertEquals(AgentRunner.ToolUse.Status.OK,
            AgentRunner.classifyOutcome(success, success.text(), 5, budget),
            "non-legacy ToolReply is authoritative; text must not flip status");
    }

    /**
     * 成功的 JSON 载荷里带解释性文案，不能被误判成失败。
     * 实测事故：screen_stocks 本地兜底写「实时行情不可用，基于本地最近收盘…」，
     * 命中下面的 contains("不可用") 规则 → 结果被记成失败，模型据此说「0 次成功」。
     */
    @Test
    void classifyOutcomeKeepsSuccessPayloadWithNoteAsOk() {
        var budget = AgentRunner.RunBudget.of(10);
        assertEquals(AgentRunner.ToolUse.Status.OK,
            AgentRunner.classifyOutcome(
                "{\"criteria\":\"maGoldenCross\",\"source\":\"local\","
                    + "\"note\":\"实时行情暂缺，基于本地最近收盘（2026-11-19）\"}", 5, budget));
        // 失败家族仍要识别（分析师 failMessage 依赖 contains）
        assertEquals(AgentRunner.ToolUse.Status.FAILED,
            AgentRunner.classifyOutcome("政策分析暂不可用", 5, budget));
    }

    @Test
    void ledgerTextIsAuthoritativeAndCountsBothWays() {
        String text = AgentRunner.ledgerText(List.of(ok("get_quote"), ok("ask_analyst"),
            failed("search_news", "Error: timeout")));
        assertTrue(text.contains("共 3 次调用：成功 2，失败/超时/空 1"), text);
        assertTrue(text.contains("get_quote [OK]"), text);
        assertTrue(text.contains("search_news [FAILED]"), text);
        assertTrue(text.contains("不得凭印象声称"), "必须显式禁止凭印象自述: " + text);
        // 按工具聚合（部分成功必须显式计数——真实事故：3 成功 3 预算耗尽被说成全部失败）
        assertTrue(text.contains("按工具："), text);
        assertTrue(text.contains("：成功 1 / 共 1"), text);
    }

    @Test
    void ledgerTextHandlesEmptyTrace() {
        String text = AgentRunner.ledgerText(List.of());
        assertTrue(text.contains("未调用任何工具"), text);
        assertTrue(text.contains("未经工具核验"), "无工具时必须要求声明未核验: " + text);
    }
}
