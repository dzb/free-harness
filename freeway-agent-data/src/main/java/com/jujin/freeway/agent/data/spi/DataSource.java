package com.jujin.freeway.agent.data.spi;

import com.jujin.freeway.agent.data.Market;
import com.jujin.freeway.agent.data.model.DataCategory;
import com.jujin.freeway.agent.data.model.DataItem;
import com.jujin.freeway.agent.data.model.DataTopic;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Stable interface for the diagnosis engine to consume data.
 * The engine calls fetch() and receives categorized DataItems.
 * External sources can change without affecting engine code.
 */
public interface DataSource {

    /** Fetch data items for a single topic. Never returns null. */
    List<DataItem> fetch(DataTopic topic, String code, Market market);

    /** Fetch multiple topics at once. */
    default Map<DataTopic, List<DataItem>> fetchBatch(Set<DataTopic> topics, String code, Market market) {
        var results = new LinkedHashMap<DataTopic, List<DataItem>>();
        for (var topic : topics) results.put(topic, fetch(topic, code, market));
        return results;
    }

    /** Group items by category for analyst-specific routing. */
    default Map<DataCategory, List<DataItem>> groupByCategory(List<DataItem> items) {
        var result = new LinkedHashMap<DataCategory, List<DataItem>>();
        for (var item : items)
            result.computeIfAbsent(item.category(), k -> new java.util.ArrayList<>()).add(item);
        return result;
    }

    /** Health check: verify at least one adapter per topic is reachable. */
    Map<DataTopic, Boolean> healthCheck();
}
