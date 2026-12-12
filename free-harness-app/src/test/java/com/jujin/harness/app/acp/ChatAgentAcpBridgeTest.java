package com.jujin.harness.app.acp;

import com.jujin.harness.agent.approval.ApprovalMode;
import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.ChatMessage;
import com.jujin.harness.app.chat.ChatSessionStore;
import com.jujin.harness.app.goal.GoalStore;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** ACP 桥：只读会话、close 不删历史。 */
class ChatAgentAcpBridgeTest {

    private ChatAgent agent(ChatSessionStore sessions) {
        return new ChatAgent(null, null, null, null, sessions, null, null, null,
            null, null, null, null, null, new GoalStore(), null, false);
    }

    @Test
    void newSessionIsReadonly() {
        var sessions = new ChatSessionStore(false);
        var chat = agent(sessions);
        var bridge = new ChatAgentAcpBridge(chat);

        String sid = bridge.newSession("/tmp");

        assertNotNull(sid);
        assertEquals("local", chat.sessionOwner(sid));
        assertEquals(ApprovalMode.READONLY, chat.approvalMode(sid));
    }

    @Test
    void closeStopsButKeepsHistory() {
        var sessions = new ChatSessionStore(false);
        var chat = agent(sessions);
        var bridge = new ChatAgentAcpBridge(chat);
        String sid = bridge.newSession("/tmp");
        sessions.addMessageWithResult(sid, ChatMessage.user("你好"));

        bridge.close(sid);

        assertEquals("local", chat.sessionOwner(sid), "close 不删会话");
        assertEquals(1, sessions.getMessages(sid).size(), "close 不清历史");
        assertEquals(ApprovalMode.READONLY, chat.approvalMode(sid));
    }
}
