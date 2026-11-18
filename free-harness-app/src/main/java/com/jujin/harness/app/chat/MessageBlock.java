package com.jujin.harness.app.chat;

import java.util.List;

/**
 * 消息块 — assistant 消息的结构化内容序列（对标 chat-demo 的 ReplyBlock）。
 *
 * <p>2026-11-16：ChatMessage 此前把 assistant 回复压平成一个 content 字符串，
 * 工具轨迹与思考过程全部丢失——下一轮追问"刚才那个 PE 多少"时模型不知道自己
 * 上一轮查过什么，只能重新调用工具或编造。
 *
 * <p>块模型的核心价值是**回放时可按块类型做选择**：正文必回放、工具调用与结果
 * 摘要回放（让模型知道查过什么）、思考默认不回放（省 token）、附件只回放名称。
 * 策略见 {@link ChatReplayPolicy}。
 *
 * <p>与 chat-demo 的差异：我们用 OpenAI 兼容协议，没有 signature 加密凭证；
 * 工具结果的全量文本存 sidecar（{@code sessions/blocks/{sessionId}/{blockId}}），
 * 回放时按需注入——这是 signature 机制的等价物。
 */
public sealed interface MessageBlock {

    /** 块类型标识（落盘 JSON 的 {@code type} 字段）。 */
    String type();

    /** 模型正文。 */
    record Text(String text) implements MessageBlock {
        @Override public String type() { return "text"; }
    }

    /**
     * 推理过程（thinking 模型才有）。
     *
     * @param signature 上游回传的签名字段（DeepSeek 用于解密恢复；我们只原样存）
     */
    record Thinking(String thinking, String signature) implements MessageBlock {
        @Override public String type() { return "thinking"; }
    }

    /** 工具调用（参数摘要，非全文——全文在 ToolResult.detailRef 里）。 */
    record ToolUse(String toolCallId, String name, String argsSummary) implements MessageBlock {
        @Override public String type() { return "tool_use"; }
    }

    /**
     * 工具结果。
     *
     * @param summary   摘要（回放用，AgentRunner.toolTrace 的 resultSummary，≤200 字符）
     * @param detailRef 全文 sidecar 名（sessions/blocks/{sessionId}/{detailRef}）；
     *                  null = 无全文（结果本身就短）
     */
    record ToolResult(String toolCallId, String name, String summary, String detailRef)
            implements MessageBlock {
        @Override public String type() { return "tool_result"; }
    }

    /** 附件引用（只回放名称与类别——内容不重复注入，避免历史膨胀）。 */
    record Attachment(String name, String attachmentId, String kind) implements MessageBlock {
        @Override public String type() { return "attachment"; }
    }

    /** 便捷：把块序列里的所有 Text 拼成纯文本（兼容需要字符串的旧消费方）。 */
    static String textOf(List<MessageBlock> blocks) {
        if (blocks == null || blocks.isEmpty()) return "";
        var sb = new StringBuilder();
        for (var b : blocks) if (b instanceof Text t) sb.append(t.text());
        return sb.toString();
    }
}
