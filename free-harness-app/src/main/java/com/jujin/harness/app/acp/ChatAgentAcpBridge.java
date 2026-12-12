package com.jujin.harness.app.acp;

import com.jujin.harness.agent.approval.ApprovalMode;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.app.chat.ChatAgent;
import com.jujin.harness.app.chat.ChatSessionStore;
import java.util.function.BooleanSupplier;

/**
 * ACP 只读桥：新建会话即 READONLY（写工具直接拒绝、不接 HITL），cwd 仅保存不绑定工具。
 */
final class ChatAgentAcpBridge implements AcpAgentPort {

    private final ChatAgent chatAgent;

    ChatAgentAcpBridge(ChatAgent chatAgent) { this.chatAgent = chatAgent; }

    @Override
    public String newSession(String cwd) {
        String sid = chatAgent.createSession(ChatAgent.DEFAULT_USER_ID,
            ChatSessionStore.DEFAULT_ACCOUNT);
        chatAgent.setApprovalMode(sid, ApprovalMode.READONLY);
        return sid;
    }

    @Override
    public ChatAgent.ChatResponse prompt(String chatSessionId, String text, AcpPromptSink sink) {
        return chatAgent.chat(ChatAgent.DEFAULT_USER_ID, text,
            new ChatAgent.ChatListener() {
                @Override public void onToolUse(AgentRunner.ToolUse use) {
                    if (sink != null) sink.onToolUse(use);
                }
                @Override public void onDelta(String delta) {
                    if (sink != null) sink.onDelta(delta);
                }
            }, chatSessionId, null, ChatSessionStore.DEFAULT_ACCOUNT);
    }

    @Override
    public ChatAgent.ChatResponse prompt(String chatSessionId, String text, AcpPromptSink sink,
                                         BooleanSupplier cancelled) {
        if (cancelled != null && cancelled.getAsBoolean()) {
            return ChatAgent.ChatResponse.error("已取消", "cancelled");
        }
        return chatAgent.chat(ChatAgent.DEFAULT_USER_ID, text,
            new ChatAgent.ChatListener() {
                @Override public void onToolUse(AgentRunner.ToolUse use) {
                    if (sink != null) sink.onToolUse(use);
                }
                @Override public void onDelta(String delta) {
                    if (sink != null) sink.onDelta(delta);
                }
            }, chatSessionId, null, ChatSessionStore.DEFAULT_ACCOUNT, cancelled);
    }

    @Override public void cancel(String chatSessionId) { chatAgent.stop(chatSessionId); }

    @Override public void close(String chatSessionId) { chatAgent.stop(chatSessionId); }
}
