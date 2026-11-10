package com.jujin.harness.market.spi;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * Adapter wrapping a single external data source.
 * Each adapter owns its HttpClient, parses its response, and returns DataItems.
 */
public interface SourceAdapter {

    /** Unique logical name, e.g. "tencent-quote", "sina-kline". */
    String name();

    /** Topics this adapter can handle. */
    Set<DataTopic> topics();

    /** Markets this adapter supports. */
    Set<Market> markets();

    /**
     * Fetch data items. Return empty list on "no data", throw on "source down"
     * to trigger fallback chain in DataFeed.
     */
    List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception;

    /**
     * Fetch data items as-of a specific date (for backtest replay).
     * Default implementation ignores the date — override for date-aware adapters.
     */
    default List<DataItem> fetch(DataTopic topic, String code, Market market, LocalDate asOfDate) throws Exception {
        return fetch(topic, code, market);
    }

    /** Enable/disable this adapter at runtime. */
    default boolean isEnabled() { return true; }
    default void setEnabled(boolean enabled) {}
}
