package com.jujin.agent.data;

import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.extension.Extension;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * Multi-source data feed backed by a Freeway {@link Extension}.
 *
 * <p>Contribution order = fallback order: first adapter for a
 * topic/market is primary; empty results or exceptions fall through.
 */
public final class DataFeed {

    private static final Logger log = LoggerFactory.getLogger(DataFeed.class);

    private final Extension<SourceAdapter> adapters;

    public DataFeed(Extension<SourceAdapter> adapters) {
        this.adapters = adapters;
    }

    public List<DataItem> fetch(DataTopic topic, String code, Market market) {
        List<String> errors = new ArrayList<>();
        for (var a : adapters.all()) {
            if (!a.isEnabled() || !a.topics().contains(topic) || !a.markets().contains(market))
                continue;
            try {
                var items = a.fetch(topic, code, market);
                if (!items.isEmpty()) {
                    log.debug("{} → {} items for {}@{}", a.name(), items.size(), code, market);
                    return items;
                }
            } catch (Exception e) {
                errors.add(a.name() + ": " + e.getMessage());
                log.warn("{} failed for {}@{}: {}", a.name(), code, market, e.getMessage());
            }
        }
        if (!errors.isEmpty()) log.warn("All adapters failed for {}@{}: {}", code, market, errors);
        return List.of();
    }

    public Map<DataTopic, List<DataItem>> fetchBatch(Set<DataTopic> topics, String code, Market market) {
        var results = new LinkedHashMap<DataTopic, List<DataItem>>();
        for (var topic : topics) results.put(topic, fetch(topic, code, market));
        return results;
    }

    public Map<DataCategory, List<DataItem>> groupByCategory(List<DataItem> items) {
        var result = new LinkedHashMap<DataCategory, List<DataItem>>();
        for (var item : items)
            result.computeIfAbsent(item.category(), k -> new ArrayList<>()).add(item);
        return result;
    }

    public Map<DataTopic, Boolean> healthCheck() {
        var result = new LinkedHashMap<DataTopic, Boolean>();
        for (var topic : DataTopic.values()) {
            try { result.put(topic, !fetch(topic, "600519", Market.CN).isEmpty()); }
            catch (Exception e) { result.put(topic, false); }
        }
        return result;
    }
}
