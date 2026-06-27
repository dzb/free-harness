package com.jujin.freeway.agent.data.provider;

import com.jujin.freeway.agent.data.Market;
import com.jujin.freeway.agent.data.model.*;
import com.jujin.freeway.agent.data.spi.*;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Orchestrates SourceAdapters with priority-based fallback chains.
 * Adapters are registered, sorted by priority, and enabled/disabled at runtime.
 */
public final class DataProvider implements DataSource {

    private static final Logger log = LoggerFactory.getLogger(DataProvider.class);

    private final List<SourceAdapter> adapters = new CopyOnWriteArrayList<>();
    private final Map<DataTopic, List<String>> fallbackChains = new ConcurrentHashMap<>();

    /** Register an adapter. Auto-sorted by priority. */
    public synchronized void register(SourceAdapter adapter) {
        adapters.add(adapter);
        adapters.sort(Comparator.comparingInt(SourceAdapter::priority));
        log.info("Registered adapter: {} (p={}, topics={})", adapter.name(), adapter.priority(), adapter.topics());
    }

    public void unregister(String name) { adapters.removeIf(a -> a.name().equals(name)); }

    /** Override priority-based chain with explicit adapter name order. */
    public void setFallbackChain(DataTopic topic, List<String> names) {
        fallbackChains.put(topic, List.copyOf(names));
    }

    // ── DataSource ─────────────────────────────────────

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) {
        var candidates = resolveAdapters(topic, market);
        List<String> errors = new ArrayList<>();
        for (var adapter : candidates) {
            if (!adapter.isEnabled()) continue;
            try {
                var items = adapter.fetch(topic, code, market);
                if (!items.isEmpty()) {
                    log.debug("{} returned {} items for {}@{}", adapter.name(), items.size(), code, market);
                    return items;
                }
            } catch (Exception e) {
                errors.add(adapter.name() + ": " + e.getMessage());
                log.warn("{} failed for {}@{}: {}", adapter.name(), code, market, e.getMessage());
            }
        }
        if (!errors.isEmpty()) log.warn("All adapters failed for {}@{}: {}", code, market, errors);
        return List.of();
    }

    @Override
    public Map<DataTopic, Boolean> healthCheck() {
        var result = new LinkedHashMap<DataTopic, Boolean>();
        for (var topic : DataTopic.values()) {
            try { result.put(topic, !fetch(topic, "600519", Market.CN).isEmpty()); }
            catch (Exception e) { result.put(topic, false); }
        }
        return result;
    }

    private List<SourceAdapter> resolveAdapters(DataTopic topic, Market market) {
        var chain = fallbackChains.get(topic);
        if (chain != null) {
            return chain.stream()
                .map(name -> adapters.stream().filter(a -> a.name().equals(name)).findFirst().orElse(null))
                .filter(Objects::nonNull)
                .filter(a -> a.topics().contains(topic) && a.markets().contains(market))
                .toList();
        }
        return adapters.stream()
            .filter(a -> a.topics().contains(topic) && a.markets().contains(market))
            .toList();
    }
}
