package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** “好的，做一次完整的诊断”这类省略主语的续句，应从紧邻 assistant 消息恢复代码。 */
class ChatDeepDiagnosisContextTest {

    @Test
    void followUpWithoutCodeGetsClassifiedAsClarification() {
        var c = new IntentClassifier().classify("好的，做一次完整的诊断");
        assertTrue(c.needsClarification(), "没有 code 的续句目前会落入 clarification");
    }

    @Test
    void recentAssistantSingleCodeIsReused() {
        var messages = List.of(
            ChatMessage.user("再看看宁德时代，跌到200后怎么看？"),
            ChatMessage.assistant("需要我对宁德时代（300750）发起一次完整诊断吗？"),
            ChatMessage.user("好的，做一次完整的诊断"));
        assertEquals("300750", ChatDiagnosisCommands.recentAssistantCode(messages));
    }

    @Test
    void multipleCodesInAssistantMessageAreAmbiguous() {
        var messages = List.of(
            ChatMessage.assistant("可以对比 300750 和 600519。"),
            ChatMessage.user("做一次完整诊断"));
        assertNull(ChatDiagnosisCommands.recentAssistantCode(messages));
    }

    @Test
    void noAssistantCodeDoesNotReachFarBack() {
        var messages = List.of(
            ChatMessage.assistant("300750 之前提过"),
            ChatMessage.assistant("需要我继续吗？"),
            ChatMessage.user("好的，做一次完整的诊断"));
        assertNull(ChatDiagnosisCommands.recentAssistantCode(messages));
    }
}
