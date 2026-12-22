package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 审批卡的人类可读投影（标题/摘要）。 */
class ChatApprovalViewTest {

    @Test
    void titleFallsBackToToolName() {
        assertTrue(ChatAgent.approvalTitle("memory_write").contains("长期记忆"));
        assertTrue(ChatAgent.approvalTitle("delete_research_task").contains("不可恢复"));
        assertEquals("unknown_tool", ChatAgent.approvalTitle("unknown_tool"));
    }

    @Test
    void summaryPicksHumanRelevantKeysAndHidesBodies() {
        String s = ChatAgent.approvalSummary(
            "{\"code\":\"600519\",\"note\":\"这次先观察\",\"content\":\"很长的正文不应出现\"}");
        assertTrue(s.contains("code=600519"), s);
        assertTrue(s.contains("note=这次先观察"), s);
        assertFalse(s.contains("很长的正文"), "正文内容不进摘要");
    }

    @Test
    void emptyArgsHaveReadableSummary() {
        assertEquals("无参数", ChatAgent.approvalSummary(null));
        assertEquals("无参数", ChatAgent.approvalSummary(""));
        assertEquals("无参数", ChatAgent.approvalSummary("{}"));
    }

    @Test
    void diagnosisDepthIsVisibleInApprovalCard() {
        String s = ChatAgent.approvalSummary(
            "{\"code\":\"300750\",\"depth\":\"full\",\"waitSeconds\":60}");
        assertTrue(s.contains("depth=full"), "审批 full 诊断必须让用户看到读深度: " + s);
        assertTrue(s.contains("waitSeconds=60"), s);
    }
}
