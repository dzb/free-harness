package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** chat 的工具面：run_diagnosis 必须在（否则「诊断一下茅台」答"没有这个能力"）。 */
class ChatSpecTest {

    @Test
    void chatBudgetCoversMultiStepResearch() {
        // 2026-11-21 实机：3 轮在多步研究型提问上会"正查到一半被截断"（诊断已发起、预算已尽，
        // 连 get_latest_diagnosis 都发不出去）。6 轮覆盖"查行情→查事件→诊断→查结果"。
        assertEquals(8, ChatAgent.CHAT_MAX_TURNS);
    }

    @Test
    void sameDayFormalReportReuseRequiresNoMaterialAndNoExplicitAccount() {
        assertTrue(ChatDiagnosisCommands.shouldReuseSameDayReport(false, false));
        assertFalse(ChatDiagnosisCommands.shouldReuseSameDayReport(true, false),
            "带新材料必须重跑");
        assertFalse(ChatDiagnosisCommands.shouldReuseSameDayReport(false, true),
            "显式账户可能换了账户，不能复用");
    }

    @Test
    void onlySuccessfulWebToolCountsAsVerified() {
        var ok = new com.jujin.harness.agent.runner.AgentRunner.ToolUse(
            "web_search", "", "结果", 10,
            com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status.OK);
        var failed = new com.jujin.harness.agent.runner.AgentRunner.ToolUse(
            "web_fetch", "", "Error: timeout", 10,
            com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status.FAILED);
        var local = new com.jujin.harness.agent.runner.AgentRunner.ToolUse(
            "get_quote", "", "12.3", 10,
            com.jujin.harness.agent.runner.AgentRunner.ToolUse.Status.OK);
        assertTrue(ChatAgent.hasSuccessfulWebTool(java.util.List.of(ok, local)));
        assertFalse(ChatAgent.hasSuccessfulWebTool(java.util.List.of(failed, local)));
        assertFalse(ChatAgent.hasSuccessfulWebTool(java.util.List.of()));
    }

    @Test
    void wrapupTimeoutHasItsOwnAnswerText() {
        var text = ChatAgent.nullAnswerText(
            com.jujin.harness.agent.runner.AgentRunner.StopReason.WRAPUP_TIMEOUT);
        assertTrue(text.contains("超出时长上限"), text);
        assertFalse(text.contains("抱歉"), "收尾超时不能复用通用道歉语");
        assertTrue(ChatAgent.nullAnswerText(
            com.jujin.harness.agent.runner.AgentRunner.StopReason.BUDGET_EXHAUSTED).contains("抱歉"));
        assertTrue(ChatAgent.nullAnswerText(
            com.jujin.harness.agent.runner.AgentRunner.StopReason.HARD_ABORT).contains("异常循环"));
    }

    @Test
    void chatToolFaceIncludesRunDiagnosis() {
        assertTrue(ChatAgent.SPEC.abilityIds().contains("diagnosis-run"),
            "chat 必须能发起新诊断: " + ChatAgent.SPEC.abilityIds());
        assertTrue(ChatAgent.SPEC.abilityIds().contains("diagnosis-history"),
            "读缓存能力不能被挤掉");
    }

    @Test
    void chatToolFaceIncludesResearchLoop() {
        assertTrue(ChatAgent.SPEC.abilityIds().contains("research"),
            "研究闭环（thesis/笔记/催化剂）必须在对话面: " + ChatAgent.SPEC.abilityIds());
        assertTrue(ChatAgent.SPEC.abilityIds().contains("brief"),
            "研究简报必须在对话面");
        assertFalse(ChatAgent.SPEC.denies("thesis_save"));
        assertFalse(ChatAgent.SPEC.denies("get_research_brief"));
        assertFalse(ChatAgent.SPEC.denies("backfill_data"),
            "深度回填必须能从对话触发，审批由 owner 策略处理");
        assertFalse(ChatAgent.SPEC.denies("get_job_status"),
            "异步任务进度必须能从对话查询");
    }
}
