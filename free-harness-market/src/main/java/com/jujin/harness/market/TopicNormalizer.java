package com.jujin.harness.market;

import com.jujin.harness.market.model.DataCategory;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Normalizes raw DataItems from multiple adapters into a single
 * merged DataItem per topic — deduplication, sorting, merging.
 */
public final class TopicNormalizer {

    private TopicNormalizer() {}

    /** Normalize all items for a topic into one DataItem, or empty. */
    public static DataItem normalize(DataTopic topic, List<DataItem> items) {
        if (items.isEmpty()) return empty(topic);
        return switch (topic) {
            case NEWS -> normalizeNews(items);
            case QUOTE -> mergeFirst(items);
            case KLINE_DAILY, KLINE_WEEKLY, KLINE_MONTHLY -> mergeKLine(items);
            case SENTIMENT -> mergeText(items, "情绪分析");
            case FINANCIALS, FUND_FLOW, SIGNALS -> mergeFirst(items);
            case INDUSTRY -> mergeFirst(items);
            case POLICY -> mergeFirst(items);
        };
    }

    // ── NEWS: merge all articles, dedup by title similarity, sort by date ──

    private static DataItem normalizeNews(List<DataItem> items) {
        int maxCred = items.stream().mapToInt(DataItem::credibility).max().orElse(0);
        var articles = new LinkedHashMap<String, String>(); // key=date+title, value=text
        for (var item : items) {
            for (String line : item.content().split("\n")) {
                line = line.strip();
                if (line.isBlank() || line.startsWith("财联社") || line.startsWith("雪球")
                    || line.startsWith("近期") || line.startsWith("东方财富")) continue;
                String key = line.length() > 60 ? line.substring(0, 60) : line;
                articles.putIfAbsent(key, line);
            }
        }
        if (articles.isEmpty()) return empty(DataTopic.NEWS);
        var sb = new StringBuilder("综合新闻 (" + articles.size() + " 条, 多源合并):\n");
        for (var a : articles.values())
            sb.append(a).append("\n");
        String code = items.isEmpty() ? null : items.get(0).stockCode();
        return new DataItem(DataCategory.NEWS, "news", "merged", maxCred,
            Instant.now(), code, sb.toString());
    }

    // ── Generic: merge all text content, dedup ──

    private static DataItem mergeText(List<DataItem> items, String label) {
        // 空列表防御（审计 2026-11-18 P3）：normalize() 入口已判空，此处再守一道——
        // 潜伏 NPE（items.get(0)）在新调用路径接入时会被触发
        if (items.isEmpty()) return empty(label);
        int maxCred = items.stream().mapToInt(DataItem::credibility).max().orElse(0);
        var seen = new LinkedHashSet<String>();
        for (var item : items) {
            for (String line : item.content().split("\n")) {
                line = line.strip();
                if (!line.isBlank()) seen.add(line);
            }
        }
        if (seen.isEmpty()) return empty(items.get(0).subCategory());
        String content = seen.stream().collect(Collectors.joining("\n"));
        return new DataItem(items.get(0).category(), items.get(0).subCategory(),
            "merged", maxCred, Instant.now(), items.get(0).stockCode(), content);
    }

    // ── KLINE_DAILY: merge by date, prefer highest credibility source ──

    private static DataItem mergeKLine(List<DataItem> items) {
        int maxCred = items.stream().mapToInt(DataItem::credibility).max().orElse(0);
        // Sort items by credibility descending so highest-cred sources write first
        var sorted = items.stream()
            .sorted(Comparator.comparingInt(DataItem::credibility).reversed())
            .toList();
        // TreeMap keyed by date string (dedup — first write wins, which is highest cred)
        var merged = new TreeMap<String, String>();
        for (var item : sorted) {
            for (String line : item.content().split("\n")) {
                line = line.strip();
                if (line.isBlank()) continue;
                // Extract leading date YYYY-MM-DD as dedup key
                String dateKey = line.length() >= 10 ? line.substring(0, 10) : line;
                merged.putIfAbsent(dateKey, line);
            }
        }
        if (merged.isEmpty()) return empty(DataTopic.KLINE_DAILY);
        var sb = new StringBuilder("日K线 (" + merged.size() + " 条, 多源合并):\n");
        for (var line : merged.values())
            sb.append(line).append("\n");
        var cat = items.get(0).category();
        var sub = items.get(0).subCategory();
        String code = items.isEmpty() ? null : items.get(0).stockCode();
        return new DataItem(cat, sub, "merged", maxCred,
            Instant.now(), code, sb.toString());
    }

    // ── Fallback: use first non-empty ──

    private static DataItem mergeFirst(List<DataItem> items) {
        return items.stream()
            .filter(i -> !i.content().isBlank())
            .max(Comparator.comparingInt(DataItem::credibility))
            .orElse(empty(items.isEmpty() ? DataTopic.QUOTE : null));
    }

    private static DataItem empty(DataTopic topic) { return empty("empty"); }

    private static DataItem empty(String subCategory) {
        return new DataItem(DataCategory.MARKET, subCategory, "system", 0,
            Instant.now(), null, "");
    }
}
