package com.jujin.harness.app.tui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 审批续流：最终 response 带状态前缀时不应把已流式的正文再渲染一遍。 */
class TuiChatViewDedupeTest {

    private static final String STREAMED = "完整诊断已经发起了，但到现在还没跑完。";

    @Test
    void approvalPrefixIsIgnoredWhenComparingStreamedContent() {
        assertTrue(TuiChatView.alreadyStreamed(
            "📝 已按你的批准执行。\n\n" + STREAMED, STREAMED));
        assertTrue(TuiChatView.alreadyStreamed(
            "⏭ 已按你的决定跳过本次工具调用。\n\n" + STREAMED, STREAMED));
        assertTrue(TuiChatView.alreadyStreamed("  " + STREAMED + "\n", STREAMED + "\n"));
    }

    @Test
    void differentFinalTextIsNotTreatedAsAlreadyStreamed() {
        assertFalse(TuiChatView.alreadyStreamed(STREAMED + "（追加了结论）", STREAMED),
            "末尾不一致时必须重渲，不能吞答案");
        assertFalse(TuiChatView.alreadyStreamed("别的内容", STREAMED));
        assertFalse(TuiChatView.alreadyStreamed("", STREAMED));
        assertFalse(TuiChatView.alreadyStreamed(STREAMED, ""));
    }
}
