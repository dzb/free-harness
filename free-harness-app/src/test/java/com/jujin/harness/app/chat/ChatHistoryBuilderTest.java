package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 多轮历史分层：最近完整 / 之后摘要 / 更早结论 + 总预算。 */
class ChatHistoryBuilderTest {

    private static ChatMessage assistant(String text, String detailRef) {
        return ChatMessage.assistantOf(List.of(
            new MessageBlock.ToolUse("call-" + text, "get_quote", "{\"code\":\"600519\"}"),
            new MessageBlock.ToolResult("call-" + text, "get_quote", "summary-" + text, detailRef),
            new MessageBlock.Text(text)));
    }

    private static List<ChatMessage> fourRounds() {
        var all = new ArrayList<ChatMessage>();
        for (int i = 0; i < 4; i++) {
            all.add(ChatMessage.user("u" + i));
            all.add(assistant("a" + i, "detail-" + i + ".txt"));
        }
        all.add(ChatMessage.user("current"));   // 本轮，不参与历史
        return all;
    }

    private static List<String> assistantTexts(List<Map<String, Object>> history) {
        return history.stream()
            .filter(m -> "assistant".equals(m.get("role")))
            .map(m -> String.valueOf(m.get("content")))
            .toList();
    }

    @Test
    void recentFullThenDigestThenFinal() {
        var policy = new ChatHistoryPolicy(4, 1, 1, 1500, 4000, 4000, 4000, 20_000);
        var history = ChatHistoryBuilder.build(fourRounds(), policy,
            ChatReplayPolicy.defaults(),
            ref -> ref == null ? null : "FULL-" + ref);

        var assistants = assistantTexts(history);
        assertEquals(4, assistants.size(), "4 个已完成的成对轮次都应进入上下文");
        // 旧→新：a0 FINAL、a1 FINAL、a2 DIGEST、a3 FULL
        assertFalse(assistants.get(0).contains("⇢"), "更早轮次只留结论");
        assertFalse(assistants.get(1).contains("⇢"), "更早轮次只留结论");
        assertTrue(assistants.get(2).contains("⇠ get_quote → summary-a2"),
            "摘要轮回放工具摘要: " + assistants.get(2));
        assertFalse(assistants.get(2).contains("FULL-detail-2"), "摘要轮不加载全文");
        assertTrue(assistants.get(3).contains("FULL-detail-3.txt"),
            "最近轮次使用 sidecar 全文: " + assistants.get(3));
    }

    @Test
    void missingDetailFallsBackToSummary() {
        var policy = new ChatHistoryPolicy(1, 1, 0, 1500, 4000, 4000, 4000, 20_000);
        var history = ChatHistoryBuilder.build(List.of(
                ChatMessage.user("u"), assistant("a", "missing.txt"), ChatMessage.user("current")),
            policy, ChatReplayPolicy.defaults(), ref -> null);
        var assistants = assistantTexts(history);
        assertEquals(1, assistants.size());
        assertTrue(assistants.get(0).contains("summary-a"), assistants.get(0));
        assertFalse(assistants.get(0).contains("missing.txt"), assistants.get(0));
    }

    @Test
    void totalBudgetKeepsMostRecentAndStaysBounded() {
        var policy = new ChatHistoryPolicy(4, 2, 2, 20, 60, 40, 20, 120);
        var history = ChatHistoryBuilder.build(fourRounds(), policy,
            ChatReplayPolicy.defaults(), ref -> null);
        int total = history.stream()
            .mapToInt(m -> String.valueOf(m.get("content")).length()).sum();
        assertTrue(total <= policy.totalBudgetChars(), "总预算不得超: " + total);

        var assistants = assistantTexts(history);
        assertFalse(assistants.isEmpty());
        // 最近一轮优先保留
        assertTrue(assistants.get(assistants.size() - 1).contains("a3"),
            "预算紧张时最近轮次优先: " + assistants);
    }

    @Test
    void approvalCardBeforeFinalAnswerDoesNotHideTheAnswer() {
        // 真机回归（2026-12-09）：审批挂起会先写一条 assistant 审批卡，续跑后再写
        // 最终回答；旧算法从当前 user 往前紧邻配对，会选中审批卡并丢掉最终回答。
        var all = new ArrayList<ChatMessage>();
        all.add(ChatMessage.user("帮我看看 600519"));
        all.add(ChatMessage.assistant("⏸ 需要你的批准才能执行 1 个工具调用：memory_write"));
        all.add(ChatMessage.assistant("这是最终回答：当前估值中性。"));
        all.add(ChatMessage.user("当前问题"));

        var history = ChatHistoryBuilder.build(all, ChatHistoryPolicy.defaults(),
            ChatReplayPolicy.defaults(), null);
        var assistants = assistantTexts(history);
        assertEquals(1, assistants.size(), "审批卡不是最终回答，只应回放一轮: " + history);
        assertTrue(assistants.get(0).contains("最终回答"), "必须选中审批后的最终回答: " + assistants);
        assertFalse(assistants.get(0).contains("memory_write"), "审批卡不应冒充回答: " + assistants);
    }

    @Test
    void multipleAssistantMessagesPerRoundUseTheLastAnswer() {
        var all = new ArrayList<ChatMessage>();
        all.add(ChatMessage.user("u0"));
        all.add(ChatMessage.assistant("审批卡 u0"));
        all.add(ChatMessage.assistant("最终 a0"));
        all.add(ChatMessage.user("u1"));
        all.add(ChatMessage.assistant("审批卡 u1"));
        all.add(ChatMessage.assistant("最终 a1"));
        all.add(ChatMessage.user("current"));

        var history = ChatHistoryBuilder.build(all, ChatHistoryPolicy.defaults(),
            ChatReplayPolicy.defaults(), null);
        var assistants = assistantTexts(history);
        assertEquals(2, assistants.size(), history.toString());
        assertTrue(assistants.get(0).contains("最终 a0"), assistants.get(0));
        assertTrue(assistants.get(1).contains("最终 a1"), assistants.get(1));
    }

    @Test
    void emptyOrUnaansweredHistoryIsSkipped() {
        assertTrue(ChatHistoryBuilder.build(List.of(), ChatHistoryPolicy.defaults(),
            ChatReplayPolicy.defaults(), null).isEmpty());
        assertTrue(ChatHistoryBuilder.build(List.of(ChatMessage.user("only")),
            ChatHistoryPolicy.defaults(), ChatReplayPolicy.defaults(), null).isEmpty());
        assertTrue(ChatHistoryBuilder.build(List.of(
                ChatMessage.user("u"), ChatMessage.assistant(""),
                ChatMessage.user("current")),
            ChatHistoryPolicy.defaults(), ChatReplayPolicy.defaults(), null).isEmpty(),
            "空回答轮不进上下文");
    }
}
