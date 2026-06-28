package com.jujin.agent.data;

import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.extension.Extension;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.time.LocalDate;

/**
 * Multi-source data feed backed by a Freeway {@link Extension}.
 *
 * <p>Contribution order = fallback order: first adapter for a
 * topic/market is primary; empty results or exceptions fall through.
 */
public final class DataFeed {

    private static final Logger LOG = LoggerFactory.getLogger(DataFeed.class);

    private final Extension<SourceAdapter> adapters;

    public DataFeed(Extension<SourceAdapter> adapters) {
        this.adapters = adapters;
    }

    /** Collect live data — same as collect(topic, code, market, null). */
    public DataItem collect(DataTopic topic, String code, Market market) {
        return collect(topic, code, market, null);
    }

    /**
     * Collect from ALL matching adapters in parallel, then normalize into a single DataItem.
     * This is the primary data acquisition method — analysis layer sees 1 DataItem per topic.
     */
    public DataItem collect(DataTopic topic, String code, Market market, LocalDate asOfDate) {
        var candidates = adapters.all().stream()
            .filter(a -> a.isEnabled() && a.topics().contains(topic) && a.markets().contains(market))
            .toList();
        if (candidates.isEmpty()) return TopicNormalizer.normalize(topic, List.of());

        // Parallel fetch from all adapters
        var allItems = new ArrayList<DataItem>();
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<java.util.concurrent.Future<List<DataItem>>>();
            for (var a : candidates) {
                futures.add(exec.submit(() -> {
                    try { return a.fetch(topic, code, market, asOfDate); }
                    catch (Exception e) { return List.<DataItem>of(); }
                }));
            }
            for (var f : futures) {
                try { allItems.addAll(f.get(30, TimeUnit.SECONDS)); }
                catch (Exception e) { LOG.warn("Adapter timeout for {}: {}", topic, e.getMessage()); }
            }
        }
        return TopicNormalizer.normalize(topic, allItems);
    }

    /** Fetch from adapters — returns first non-empty result (failover chain). */
    public List<DataItem> fetch(DataTopic topic, String code, Market market) {
        List<String> errors = new ArrayList<>();
        for (var a : adapters.all()) {
            if (!a.isEnabled() || !a.topics().contains(topic) || !a.markets().contains(market))
                continue;
            try {
                var items = a.fetch(topic, code, market);
                if (!items.isEmpty()) {
                    LOG.debug("{} → {} items for {}@{}", a.name(), items.size(), code, market);
                    return items;
                }
            } catch (Exception e) {
                errors.add(a.name() + ": " + e.getMessage());
                LOG.warn("{} failed for {}@{}: {}", a.name(), code, market, e.getMessage());
            }
        }
        if (!errors.isEmpty()) LOG.warn("All adapters failed for {}@{}: {}", code, market, errors);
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
