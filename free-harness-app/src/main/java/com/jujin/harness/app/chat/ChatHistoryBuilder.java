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
        int i = lastUserIdx - 1;
        while (i > 0 && rounds < policy.maxRounds() && total < policy.totalBudgetChars()) {
            var assistant = all.get(i);
            if (assistant.role() != ChatMessage.Role.ASSISTANT
                    || all.get(i - 1).role() != ChatMessage.Role.USER) {
                i--;
                continue;
            }

            var level = policy.detailFor(rounds);
            int remaining = policy.totalBudgetChars() - total;
            String uText = truncate(all.get(i - 1).content(), policy.userChars());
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
                i -= 2;
                continue;   // 无回答轮次不进上下文
            }

            total += aText.length() + uText.length();
            out.add(0, Map.of("role", "assistant", "content", aText));
            out.add(0, Map.of("role", "user", "content", uText));
            rounds++;
            i -= 2;
        }
        return out;
    }

    static String truncate(String content, int max) {
        if (content == null) return "";
        String c = content.strip();
        if (max <= 0) return "";
        return c.length() > max ? c.substring(0, max) + "…" : c;
    }
}
