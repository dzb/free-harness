package com.jujin.freeway.agent.data.model;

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
    String content           // formatted text for LLM consumption
) {
    /** Render as formatted text with metadata header for LLM prompt building. */
    public String toFormattedText() {
        return "[%s | %s | cred:%d/10 | %s]\n%s".formatted(
            category, source, credibility, timestamp, content);
    }

    /** Single-line summary for logging/debugging. */
    public String headline() {
        int nl = content.indexOf('\n');
        String first = nl > 0 ? content.substring(0, nl) : content;
        return "[%s] %s: %s".formatted(category, source, first);
    }
}
