package com.jujin.harness.app.chat;

import java.util.List;
import java.util.function.Function;
import com.jujin.harness.agent.util.Texts;

/**
 * 历史回放策略 — 把 assistant 的块序列转成 LLM 上下文时的选择规则。
 *
 * <p>2026-11-16 与 chat-demo 的 {@code toAssistantParam} 对标：它按块类型决定
 * 回传什么（历史思考不回传、只回传 read_link 的工具块、正文去掉 citations）。
 * 我们的默认：**工具调用与结果摘要回放、思考不回放**——追问时模型知道上一轮
 * 查过什么（省一次工具调用），但不被历史推理过程占用预算。
 *
 * <p>由 {@link ChatAgent} 持有；当前没有外部配置面，调整默认值走代码/构造参数。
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
     * 单轮回放档位（吸收自 solon-ai HistoryLevel 的 FINAL/DIGEST/FULL 分层）。
     *
     * <ul>
     *   <li>{@link #FINAL}：只回放正文与附件名——更早的轮次只保留结论；</li>
     *   <li>{@link #DIGEST}：正文 + 工具调用/结果摘要——保持当前默认行为；</li>
     *   <li>{@link #FULL}：正文 + 工具调用 + 结果全文（sidecar 可用时，按块裁剪）。</li>
     * </ul>
     */
    public enum Detail { FINAL, DIGEST, FULL }

    /** 兼容旧调用：按 DIGEST 渲染（工具摘要 + 正文，思考不回放）。 */
    public String render(List<MessageBlock> blocks, int budget) {
        return render(blocks, budget, Detail.DIGEST, null);
    }

    /**
     * 把块序列渲染成回放文本（单条 assistant 消息的上下文投影）。
     *
     * <p>格式刻意保持紧凑：工具行用 {@code ⇢} / {@code ⇠} 前缀，让模型一眼区分
     * "我查过什么"与"我说过什么"。渲染结果会作为 assistant content 回放。
     *
     * @param blocks       消息块
     * @param budget       本条消息的字符预算（超出即截断）
     * @param detail       回放档位
     * @param detailLoader 工具结果全文加载器（FULL 档用；null/返回 null 时回落摘要）
     */
    public String render(List<MessageBlock> blocks, int budget, Detail detail,
                         Function<String, String> detailLoader) {
        if (blocks == null || blocks.isEmpty()) return "";
        Detail level = detail != null ? detail : Detail.DIGEST;
        boolean withTools = level != Detail.FINAL;
        var sb = new StringBuilder();
        int limit = Math.min(Math.max(0, budget),
            totalBudgetChars > 0 ? totalBudgetChars : Math.max(0, budget));
        for (var b : blocks) {
            if (sb.length() >= limit) break;
            String line = switch (b) {
                case MessageBlock.Text t -> t.text();
                case MessageBlock.Thinking th ->
                    includeThinking ? "【思考】" + Texts.clip(th.thinking(), textBudgetChars) : null;
                case MessageBlock.ToolUse u ->
                    withTools && includeToolUse
                        ? "⇢ 调用 " + u.name() + "(" + Texts.clip(u.argsSummary(), 200) + ")" : null;
                case MessageBlock.ToolResult r -> {
                    if (!withTools || !includeToolResult) yield null;
                    String result = r.summary();
                    if (level == Detail.FULL && detailLoader != null && r.detailRef() != null) {
                        String full = detailLoader.apply(r.detailRef());
                        if (full != null && !full.isBlank()) result = full;
                    }
                    yield "⇠ " + r.name() + " → " + Texts.clip(result, textBudgetChars);
                }
                case MessageBlock.Attachment a -> "📎 " + a.name();
            };
            if (line == null || line.isBlank()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        String out = sb.toString();
        return out.length() > limit ? out.substring(0, limit) + "…" : out;
    }

}
