package com.jujin.agent.data.store;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-diagnosis data isolation envelope.
 *
 * <p>Created by {@link LocalDataStore#newSession} at the start of each diagnosis.
 * Tracks which topics have been resolved and caches results for the lifetime
 * of the diagnosis. When 6 analysts all request NEWS, only the first triggers
 * a cache-or-fetch; the rest get the session-cached result.
 *
 * <p>{@link #extend()} creates a child session that inherits already-resolved
 * topics but can re-fetch with stricter freshness requirements — used by
 * multi-round LLM data deepening.
 */
public final class DataSession {

    private final String code;
    private final Market market;
    private final LocalDate asOfDate;
    private final Map<DataTopic, List<DataItem>> resolved = new ConcurrentHashMap<>();
    private final Map<DataTopic, Instant> resolvedAt = new ConcurrentHashMap<>();

    DataSession(String code, Market market, LocalDate asOfDate) {
        this.code = code;
        this.market = market;
        this.asOfDate = asOfDate;
    }

    /** Create a child session for multi-round deepening — inherits resolved topics. */
    public DataSession extend() {
        var child = new DataSession(code, market, asOfDate);
        child.resolved.putAll(this.resolved);
        child.resolvedAt.putAll(this.resolvedAt);
        return child;
    }

    // ── package-private: only LocalDataStore mutates ──────────

    List<DataItem> getResolved(DataTopic topic) {
        return resolved.get(topic);
    }

    Instant getResolvedAt(DataTopic topic) {
        return resolvedAt.get(topic);
    }

    void recordResolved(DataTopic topic, List<DataItem> items) {
        resolved.put(topic, items);
        resolvedAt.put(topic, Instant.now());
    }

    // ── public accessors ──────────────────────────────────────

    public String code() { return code; }
    public Market market() { return market; }
    public LocalDate asOfDate() { return asOfDate; }

    public int resolvedCount() { return resolved.size(); }

    public String summary() {
        return code + "|" + market + "|" + (asOfDate != null ? asOfDate : "live")
            + " — " + resolvedCount() + " topics resolved";
    }
}
