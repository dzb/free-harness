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
    }
}
