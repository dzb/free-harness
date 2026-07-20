package com.jujin.agent.chat;

import java.time.LocalDateTime;

/**
 * 对话消息
 *
 * <p>表示对话中的一条消息。
 */
public record ChatMessage(
    Role role,
    String content,
    LocalDateTime timestamp
) {
    public enum Role {
        USER,       // 用户消息
        ASSISTANT   // 助手回复
    }

    public static ChatMessage user(String content) {
        return new ChatMessage(Role.USER, content, LocalDateTime.now());
    }

    public static ChatMessage assistant(String content) {
        return new ChatMessage(Role.ASSISTANT, content, LocalDateTime.now());
    }
}
