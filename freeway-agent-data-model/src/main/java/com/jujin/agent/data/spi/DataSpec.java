package com.jujin.agent.data.spi;

import com.jujin.agent.data.model.DataTopic;

/**
 * Declarative data specification — what data, how fresh, how many items.
 *
 * <p>Each analyst declares its requirements via {@code List<DataSpec>}.
 * The {@code LocalDataStore} resolves them with cache-or-fetch semantics:
 * if local cache has fresh-enough data, return it directly; otherwise
 * fetch from adapters, persist, and return.
 *
 * <p>Freshness uses a semantic enum rather than raw durations because
 * different data categories age at fundamentally different rates.
 */
public record DataSpec(
    DataTopic topic,       // what data to fetch
    Freshness freshness,   // how fresh the data must be
    int minItems,          // minimum items required (0 = any)
    boolean allowFetch     // if false, cache-only — never fetches live
) {

    public enum Freshness {
        /** Sub-minute — re-fetch every time (QUOTE). */
        REALTIME,
        /** Within 1 hour — stale after market session (FUND_FLOW). */
        INTRADAY,
        /** Within 1 trading day (KLINE_DAILY, SENTIMENT). */
        DAILY,
        /** Within 7 days (NEWS, SIGNALS, INDUSTRY). */
        NEWS_CYCLE,
        /** Within 30 days (FINANCIALS). */
        FUNDAMENTAL,
        /** Within 90 days — archival data (KLINE_WEEKLY, KLINE_MONTHLY). */
        STABLE
    }

    /** Create a spec with no minimum item count and fetch enabled. */
    public static DataSpec of(DataTopic topic, Freshness freshness) {
        return new DataSpec(topic, freshness, 0, true);
    }

    /** Create a spec with a minimum item count. */
    public static DataSpec of(DataTopic topic, Freshness freshness, int minItems) {
        return new DataSpec(topic, freshness, minItems, true);
    }

    /** Create a cache-only spec that never triggers a live fetch. */
    public DataSpec cacheOnly() {
        return new DataSpec(topic, freshness, minItems, false);
    }
}
