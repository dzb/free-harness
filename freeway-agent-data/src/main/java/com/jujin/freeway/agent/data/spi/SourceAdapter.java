package com.jujin.freeway.agent.data.spi;

import com.jujin.freeway.agent.data.Market;
import com.jujin.freeway.agent.data.model.DataItem;
import com.jujin.freeway.agent.data.model.DataTopic;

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
     * to trigger fallback chain in DataProvider.
     */
    List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception;

    /** Priority in fallback chain. 0 = primary, 1 = first fallback, etc. */
    int priority();

    /** Enable/disable this adapter at runtime. */
    default boolean isEnabled() { return true; }
    default void setEnabled(boolean enabled) {}
}
