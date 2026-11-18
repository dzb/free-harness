package com.jujin.harness.backtest.plugin;

import com.jujin.freeway.ioc.annotation.Inject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Registry backed by Freeway-contributed {@link StrategyPlugin}s. */
public final class StrategyPluginRegistry {

    private final Map<String, StrategyPlugin> plugins;

    @Inject
    public StrategyPluginRegistry(List<StrategyPlugin> contributed) {
        var map = new LinkedHashMap<String, StrategyPlugin>();
        for (var plugin : contributed) {
            if (plugin == null || plugin.id() == null || plugin.id().isBlank()) {
                throw new IllegalArgumentException("Strategy plugin id is required");
            }
            if (map.putIfAbsent(plugin.id(), plugin) != null) {
                throw new IllegalArgumentException("Duplicate strategy plugin: " + plugin.id());
            }
        }
        this.plugins = Map.copyOf(map);
    }

    public List<StrategyPlugin> all() { return List.copyOf(plugins.values()); }

    public StrategyPlugin require(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("strategy id required");
        var plugin = plugins.get(id);
        if (plugin == null) throw new IllegalArgumentException("Unknown strategy plugin: " + id);
        return plugin;
    }
}
