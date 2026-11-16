package com.jujin.harness.chat;

import java.util.List;

/**
 * 历史回放策略 — 把 assistant 的块序列转成 LLM 上下文时的选择规则。
 *
 * <p>2026-11-16 与 chat-demo 的 {@code toAssistantParam} 对标：它按块类型决定
 * 回传什么（历史思考不回传、只回传 read_link 的工具块、正文去掉 citations）。
 * 我们的默认：**工具调用与结果摘要回放、思考不回放**——追问时模型知道上一轮
 * 查过什么（省一次工具调用），但不被历史推理过程占用预算。
 *
 * <p>可经 {@code chat.replay.*} 配置覆盖（见 ChatAgent 构造）。
 */
public record ChatReplayPolicy(
    boolean includeThinking,
    boolean includeToolUse,
    boolean includeToolResult,
    int textBudgetChars,
    int totalBudgetChars
) {
    /** 默认：工具+结果回放，思考不回放；单块 1.5K / 整轮 8K 字符。 */
    public static ChatReplayPolicy defaults() {
        return new ChatReplayPolicy(false, true, true, 1_500, 8_000);
    }

    /**
     * 把块序列渲染成回放文本（单条 assistant 消息的上下文投影）。
     *
     * <p>格式刻意保持紧凑：工具行用 {@code ⇢} 前缀，让模型一眼区分"我查过什么"
     * 与"我说过什么"。渲染结果会作为 assistant content 回放。
     *
     * @param blocks 消息块
     * @param budget 本条消息的字符预算（超出即截断）
     */
    public String render(List<MessageBlock> blocks, int budget) {
        if (blocks == null || blocks.isEmpty()) return "";
        var sb = new StringBuilder();
        int limit = Math.min(budget, totalBudgetChars > 0 ? budget : budget);
        for (var b : blocks) {
            if (sb.length() >= limit) break;
            String line = switch (b) {
                case MessageBlock.Text t -> t.text();
                case MessageBlock.Thinking th ->
                    includeThinking ? "【思考】" + clip(th.thinking(), textBudgetChars) : null;
                case MessageBlock.ToolUse u ->
                    includeToolUse ? "⇢ 调用 " + u.name() + "(" + clip(u.argsSummary(), 200) + ")" : null;
                case MessageBlock.ToolResult r ->
                    includeToolResult
                        ? "⇠ " + r.name() + " → " + clip(r.summary(), textBudgetChars)
                        : null;
                case MessageBlock.Attachment a -> "📎 " + a.name();
            };
            if (line == null || line.isBlank()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        String out = sb.toString();
        return out.length() > limit ? out.substring(0, limit) + "…" : out;
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        String t = s.strip();
        return t.length() > max ? t.substring(0, max) + "…" : t;
    }
}
