package com.jujin.harness.app.chat;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 对话消息 — 支持结构化块序列（block delta 模型）。
 *
 * <p>2026-11-16 升级：assistant 消息不再压平成单一 {@code content} 字符串，
 * 而是携带有序 {@link MessageBlock} 序列（text / thinking / tool_use /
 * tool_result / attachment）。这让"回放历史到 LLM"可以按块类型选择：正文必回、
 * 工具摘要回、思考不回（见 {@link ChatReplayPolicy}）。
 *
 * <p>兼容性：{@link #content()} 仍是纯文本视图——v1 消息（只有 content）读入时
 * 会由一个 Text 块合成，写入方拿到的是所有 Text 块拼接。旧调用点零改动。
 *
 * @param role      消息角色
 * @param content   纯文本视图（块模型的投影；user 消息只有这一个字段有值）
 * @param blocks    结构化块序列（assistant 消息；user 消息为空表）
 * @param timestamp 时间戳
 */
public record ChatMessage(
    Role role,
    String content,
    List<MessageBlock> blocks,
    LocalDateTime timestamp
) {
    public enum Role {
        USER,       // 用户消息
        ASSISTANT   // 助手回复
    }

    /** 规范化构造：blocks 不可为 null；content 由 blocks 投影而来（若未显式给出）。 */
    public ChatMessage {
        blocks = blocks != null ? List.copyOf(blocks) : List.of();
        if (content == null) content = MessageBlock.textOf(blocks);
    }

    /** v1 兼容构造器 —— 纯文本消息（旧调用点无需改动）。 */
    public ChatMessage(Role role, String content, LocalDateTime timestamp) {
        this(role, content, List.of(), timestamp);
    }

    public static ChatMessage user(String content) {
        return new ChatMessage(Role.USER, content, List.of(), com.jujin.harness.market.TimeUtils.nowCnDateTime());
    }

    public static ChatMessage assistant(String content) {
        return new ChatMessage(Role.ASSISTANT, content, List.of(), com.jujin.harness.market.TimeUtils.nowCnDateTime());
    }

    /** assistant 消息由块序列构造（content 自动投影为 Text 块拼接）。 */
    public static ChatMessage assistantOf(List<MessageBlock> blocks) {
        return new ChatMessage(Role.ASSISTANT, null, blocks, com.jujin.harness.market.TimeUtils.nowCnDateTime());
    }

    /** 是否含结构化块（v2 写出的 assistant 消息）。 */
    public boolean hasBlocks() {
        return !blocks.isEmpty();
    }
}
