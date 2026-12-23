package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ChatPromptsTest {

    @Test
    void systemPromptIsStableAndKeepsDataDisciplineTail() {
        var prompt = ChatPrompts.systemPrompt();
        assertTrue(prompt.startsWith("你是 free-harness 的智能选股助手"));
        assertTrue(prompt.contains("本会话最多 " + ChatAgent.CHAT_MAX_TURNS + " 轮工具调用"));
        assertTrue(prompt.endsWith("降级时不要让用户以为拿到的是实时主源数据。\n"));
        assertEquals(prompt, ChatPrompts.systemPrompt());
    }
}
