package com.jujin.harness.market.memory;

import java.util.List;
import java.util.StringJoiner;

/**
 * 记忆上下文注入收口（memory-design §2.3）——chat preamble / 诊断
 * {@code getAnalystContextForPrompt} / 心跳 digest 三处消费方统一走这一个口，
 * 格式与预算一处定义（此前三处各拼各的）。
 *
 * <p>三段式输出：已知用户偏好（user/feedback，账户并集）→ 相关个股认知（stock，
 * query 匹配）→ 教训与模式（pattern/digest，query 匹配）。预算逐段截断，
 * 空段省略——无记忆时返回空串（调用方零成本跳过注入）。
 */
public final class MemoryContextBuilder {

    private MemoryContextBuilder() {}

    /**
     * @param store      记忆存储
     * @param account    当前账户（user/feedback 并集 = account + harness）
     * @param query      任务相关性查询（可为 null——null 时只出策展索引段）
     * @param budgetChars 注入字符预算（逐段扣减，超出即截断）
     * @return 上下文块（无记忆时为 ""）
     */
    public static String build(MemoryStore store, String account, String query, int budgetChars) {
        if (store == null || budgetChars <= 0) return "";
        var budget = new int[]{budgetChars};
        var sb = new StringBuilder();

        // ① 已知用户偏好与纠错（策展索引：user/feedback，账户并集）
        List<String> prefs = store.curatedIndex(account, 4).stream()
            .filter(r -> MemoryTypes.isAccountScoped(r.type()))
            .limit(4)
            .map(r -> "- [" + r.type() + "] " + oneLine(r.title(), r.content(), budget))
            .toList();
        appendSection(sb, budget, "已知用户偏好与纠错", prefs);

        // ② 相关个股认知 + 教训模式（query 排序检索；query 为空则跳过）
        if (query != null && !query.isBlank()) {
            var ranked = store.searchRanked(query, account, 8);
            var stockLines = new java.util.ArrayList<String>();
            var lessonLines = new java.util.ArrayList<String>();
            for (var hit : ranked) {
                var r = hit.rec();
                if (MemoryTypes.isAccountScoped(r.type())) continue;   // 已在 ①
                String line = "- [" + r.type() + "/Imp" + r.importance() + "] "
                    + oneLine(r.title(), r.content(), budget);
                if ("stock".equals(r.type()) && stockLines.size() < 4) stockLines.add(line);
                if (("pattern".equals(r.type()) || "digest".equals(r.type()))
                    && lessonLines.size() < 4) lessonLines.add(line);
            }
            appendSection(sb, budget, "相关个股认知", stockLines);
            appendSection(sb, budget, "相关教训与模式", lessonLines);
        }
        return sb.toString().strip();
    }

    private static void appendSection(StringBuilder sb, int[] budget,
                                      String title, List<String> lines) {
        if (lines.isEmpty()) return;
        var joiner = new StringJoiner("\n");
        int used = title.length() + 8;
        for (String line : lines) {
            if (used + line.length() > budget[0]) break;
            joiner.add(line);
            used += line.length() + 1;
        }
        if (joiner.length() == 0) return;
        if (sb.length() > 0) sb.append('\n');
        sb.append("## ").append(title).append('\n').append(joiner).append('\n');
        budget[0] -= used;
    }

    private static String oneLine(String title, String content, int[] budget) {
        String t = title != null ? title : "";
        String body = content != null ? content.replaceAll("\\s+", " ") : "";
        int max = Math.min(200, Math.max(60, budget[0]));
        String line = t + "：" + (body.length() > max ? body.substring(0, max) + "…" : body);
        return line.isBlank() ? t : line;
    }
}
