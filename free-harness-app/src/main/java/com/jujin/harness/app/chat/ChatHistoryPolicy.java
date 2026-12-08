package com.jujin.harness.app.chat;

/**
 * 多轮历史回放策略 —— 吸收自 solon-ai {@code HistoryMode} 的「越近越全」分层。
 *
 * <p>旧行为：所有轮次都按同一预算回放工具摘要。长会话里近期细节不够、
 * 旧轮次又占预算。本策略按距离分三档：
 * <ul>
 *   <li>最近 {@code fullRounds} 轮：{@link ChatReplayPolicy.Detail#FULL}，
 *       工具结果优先取 sidecar 全文（按块裁剪）；</li>
 *   <li>再往前 {@code digestRounds} 轮：{@link ChatReplayPolicy.Detail#DIGEST}，
 *       工具调用/结果摘要；</li>
 *   <li>更早的轮次：{@link ChatReplayPolicy.Detail#FINAL}，只留正文与附件名。</li>
 * </ul>
 *
 * <p>总预算仍固定（默认 8K 字符），最近轮次优先；sidecar 缺失/过短时 FULL
 * 自动回落到摘要，不影响上下文合法性。工具过程仍折在 assistant content 文本里，
 * 不重建真实 tool_calls / tool 消息——避免历史回放制造悬空 call id。
 *
 * @param maxRounds         最多回放轮数
 * @param fullRounds         最近完整回放轮数
 * @param digestRounds       其后摘要回放轮数
 * @param userChars          每条 user 消息字符上限
 * @param fullRoundBudget    FULL 轮的单轮预算（字符）
 * @param digestRoundBudget  DIGEST 轮的单轮预算
 * @param finalRoundBudget   FINAL 轮的单轮预算
 * @param totalBudgetChars   历史总预算（字符）
 */
public record ChatHistoryPolicy(int maxRounds, int fullRounds, int digestRounds,
                                int userChars, int fullRoundBudget, int digestRoundBudget,
                                int finalRoundBudget, int totalBudgetChars) {

    public ChatHistoryPolicy {
        maxRounds = Math.max(1, Math.min(50, maxRounds));
        fullRounds = Math.max(0, Math.min(maxRounds, fullRounds));
        digestRounds = Math.max(0, Math.min(maxRounds - fullRounds, digestRounds));
        userChars = Math.max(1, userChars);
        fullRoundBudget = Math.max(0, fullRoundBudget);
        digestRoundBudget = Math.max(0, digestRoundBudget);
        finalRoundBudget = Math.max(0, finalRoundBudget);
        totalBudgetChars = Math.max(1, totalBudgetChars);
    }

    /**
     * 默认：6 轮 / 最近 2 轮完整 / 再 2 轮摘要 / 其余结论；
     * 单轮 3000/2000/1500 字符，总预算 8000（与旧 HISTORY_BUDGET_CHARS 一致）。
     */
    public static ChatHistoryPolicy defaults() {
        return new ChatHistoryPolicy(6, 2, 2, 1_500, 3_000, 2_000, 1_500, 8_000);
    }

    /** @param distance 距当前轮的轮数（0 = 最近一轮） */
    public ChatReplayPolicy.Detail detailFor(int distance) {
        if (distance < fullRounds) return ChatReplayPolicy.Detail.FULL;
        if (distance < fullRounds + digestRounds) return ChatReplayPolicy.Detail.DIGEST;
        return ChatReplayPolicy.Detail.FINAL;
    }

    public int roundBudget(ChatReplayPolicy.Detail detail) {
        return switch (detail) {
            case FULL -> fullRoundBudget;
            case DIGEST -> digestRoundBudget;
            case FINAL -> finalRoundBudget;
        };
    }
}
