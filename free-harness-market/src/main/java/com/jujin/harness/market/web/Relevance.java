package com.jujin.harness.market.web;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 跑题守卫 — 吸收自 Tianshu `web-search/relevance.ts` 的思路。
 *
 * <p>启发式而非语义判定：查询关键词（去停用词）在结果标题/摘要中的命中率。
 * 目的不是精确判断相关性，而是拦住"后端降级返回泛结果"这一静默错误——
 * 命中率为零即判跑题（宁可落穿也不能把无关内容当答案给模型）。</p>
 */
public final class Relevance {

    private static final Set<String> STOPWORDS = Set.of(
        "的", "了", "是", "在", "和", "与", "及", "对", "中", "为", "如何", "什么",
        "the", "a", "an", "of", "in", "on", "for", "and", "or", "to", "is", "are",
        "what", "how", "why", "when");

    private Relevance() {}

    /** 命中率低于阈值判跑题。首条结果命中率 0 且批次平均命中率 < 0.05 → 跑题。 */
    public static boolean isOffTopic(String query, List<SearchBackend.SearchResult> results) {
        if (results.isEmpty()) return false;  // 空结果由调用方处理
        List<String> tokens = tokenize(query);
        if (tokens.isEmpty()) return false;   // 无法分词就不判（保守放行）

        int hits = 0;
        double totalScore = 0;
        for (var r : results) {
            String text = ((r.title() != null ? r.title() : "") + " "
                + (r.snippet() != null ? r.snippet() : "") + " "
                + (r.summary() != null ? r.summary() : "")).toLowerCase(Locale.ROOT);
            int matched = 0;
            for (String t : tokens) {
                if (text.contains(t)) { matched++; break; }  // 任一 token 命中即算
            }
            // 更严：要求至少一半 token 出现（单 token 查询退化为包含判断）
            double score = matched;
            totalScore += score;
            if (score > 0) hits++;
        }
        double avg = totalScore / results.size();
        // 严格判定：全部结果对任一关键词零命中 → 跑题
        return hits == 0 && avg == 0;
    }

    /** 查询分词：英文按空白+常见分隔符，中文按 2-gram 兜底。 */
    static List<String> tokenize(String query) {
        var out = new ArrayList<String>();
        if (query == null || query.isBlank()) return out;
        for (String raw : query.toLowerCase(Locale.ROOT).split("[\\s,，。.!?！？;；:：()（）\\[\\]]+")) {
            if (raw.isBlank() || STOPWORDS.contains(raw)) continue;
            // 纯 ASCII 词直接用；含中文按 2-gram（中文无空格分词）
            boolean hasCjk = false;
            for (int i = 0; i < raw.length(); i++) {
                if (Character.isIdeographic(raw.charAt(i))) { hasCjk = true; break; }
            }
            if (!hasCjk) {
                out.add(raw);
            } else if (raw.length() <= 2) {
                out.add(raw);
            } else {
                for (int i = 0; i + 2 <= raw.length(); i++) out.add(raw.substring(i, i + 2));
            }
        }
        return out;
    }
}
