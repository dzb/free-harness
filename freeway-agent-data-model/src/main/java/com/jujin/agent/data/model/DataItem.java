package com.jujin.agent.data.model;

import java.time.Instant;

/**
 * A single piece of data from an external source, tagged with metadata
 * for credibility weighting, category-based routing, and LLM prompt construction.
 */
public record DataItem(
    DataCategory category,
    String subCategory,      // e.g. "quote", "daily-kline", "financial-report", "guba-post"
    String source,           // source identifier: "tencent", "sina", "eastmoney", "yahoo"
    int credibility,         // 1 (lowest) to 10 (highest)
    Instant timestamp,       // when this data was fetched
    String stockCode,        // stock code this data belongs to (e.g. "600519"); null for legacy
    String content           // formatted text for LLM consumption
) {
    /** Render as formatted text with metadata header for LLM prompt building. */
    public String toFormattedText() {
        String codeTag = stockCode != null && !stockCode.isBlank()
            ? " | " + stockCode : "";
        return "[%s | %s%s | cred:%d/10 | %s]\n%s".formatted(
            category, source, codeTag, credibility, timestamp, content);
    }

    /** Single-line summary for logging/debugging. */
    public String headline() {
        int nl = content.indexOf('\n');
        String first = nl > 0 ? content.substring(0, nl) : content;
        return "[%s] %s: %s".formatted(category, source, first);
    }
}
