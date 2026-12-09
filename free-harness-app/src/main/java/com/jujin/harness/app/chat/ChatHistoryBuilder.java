package com.jujin.harness.app.chat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 多轮历史组装 —— 从会话消息流里取「提问 + 有回答」成对轮次，按
 * {@link ChatHistoryPolicy} 分层回放（最近完整、之后摘要、更早结论）。
 *
 * <p>只回放当前 user 之前的轮次；失败/空回答轮不进上下文；历史总预算与单轮预算
 * 都是字符数（与 {@link ChatReplayPolicy} 同口径）。
 */
final class ChatHistoryBuilder {

    private ChatHistoryBuilder() {
    }

    static List<Map<String, Object>> build(List<ChatMessage> all, ChatHistoryPolicy policy,
                                           ChatReplayPolicy replay,
                                           Function<String, String> detailLoader) {
        var out = new ArrayList<Map<String, Object>>();
        if (all == null || all.isEmpty()) return out;

        int lastUserIdx = -1;
        for (int i = all.size() - 1; i >= 0; i--) {
            if (all.get(i).role() == ChatMessage.Role.USER) {
                lastUserIdx = i;
                break;
            }
        }
        if (lastUserIdx <= 0) return out;

        int total = 0;
        int rounds = 0;
        // 从当前 user 往前找「user + 其后的最后一条 assistant」成对回放。
        // 不能假设 user 与 assistant 紧邻：审批挂起会产生两条 assistant
        // （审批卡 + 续跑后的最终回答），旧的紧邻配对会选中审批卡、丢掉最终回答。
        int i = lastUserIdx - 1;
        while (i > 0 && rounds < policy.maxRounds() && total < policy.totalBudgetChars()) {
            int userIdx = -1;
            for (int j = i; j >= 0; j--) {
                if (all.get(j).role() == ChatMessage.Role.USER) {
                    userIdx = j;
                    break;
                }
            }
            if (userIdx < 0) break;

            // 该 user 之后、当前游标之前的最后一条有内容的 assistant。
            int assistantIdx = -1;
            for (int j = i; j > userIdx; j--) {
                var candidate = all.get(j);
                if (candidate.role() == ChatMessage.Role.ASSISTANT && hasAnswer(candidate)) {
                    assistantIdx = j;
                    break;
                }
            }
            if (assistantIdx < 0) {
                i = userIdx - 1;
                continue;
            }

            var assistant = all.get(assistantIdx);
            var level = policy.detailFor(rounds);
            int remaining = policy.totalBudgetChars() - total;
            String uText = truncate(all.get(userIdx).content(), policy.userChars());
            if (uText.length() >= remaining) break;

            // 预留 1 字符给渲染器的截断省略号，保证总预算严格不超
            int aBudget = Math.min(policy.roundBudget(level),
                Math.max(0, remaining - uText.length() - 1));
            if (aBudget <= 0) break;
            String aText = assistant.hasBlocks()
                ? replay.render(assistant.blocks(), aBudget, level, detailLoader)
                : truncate(assistant.content(), aBudget);
            // 渲染器可能为截断追加省略号；最后按剩余预算硬裁，保证总预算严格不超
            int allowed = Math.max(0, remaining - uText.length());
            if (aText.length() > allowed) {
                aText = aText.substring(0, allowed);
            }
            if (aText.isBlank()) {
                i = userIdx - 1;
                continue;   // 无回答轮次不进上下文
            }

            total += aText.length() + uText.length();
            out.add(0, Map.of("role", "assistant", "content", aText));
            out.add(0, Map.of("role", "user", "content", uText));
            rounds++;
            i = userIdx - 1;
        }
        return out;
    }

    private static boolean hasAnswer(ChatMessage message) {
        if (message == null || message.role() != ChatMessage.Role.ASSISTANT) return false;
        if (message.content() != null && !message.content().isBlank()) return true;
        for (var b : message.blocks()) {
            switch (b) {
                case MessageBlock.Text t -> { if (t.text() != null && !t.text().isBlank()) return true; }
                case MessageBlock.ToolUse u -> { return true; }
                case MessageBlock.ToolResult r -> { return true; }
                case MessageBlock.Attachment a -> { return true; }
                case MessageBlock.Thinking th -> { /* 思考不算回答 */ }
            }
        }
        return false;
    }

    static String truncate(String content, int max) {
        if (content == null) return "";
        String c = content.strip();
        if (max <= 0) return "";
        return c.length() > max ? c.substring(0, max) + "…" : c;
    }
}
