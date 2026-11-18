package com.jujin.harness.backtest.plugin;

import com.jujin.freeway.ioc.annotation.Inject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Registry backed by Freeway-contributed {@link StrategyPlugin}s.
 *
 * <p>2.0.0：插件经 {@code @SubModule(BuiltinStrategyModule)} 声明式注册（S4 复验），
 * 贡献是 deferred drain 期构造——本 registry 若急切注入 {@code List<StrategyPlugin>}
 * 会在"仍发布中"被拒。按 freeway 指引（DataFeed 同款）改 {@code Supplier<List<StrategyPlugin>>}
 * 惰性读：首次消费时 drain 已完成，此后固化。
 */
public final class StrategyPluginRegistry {

    private final Supplier<List<StrategyPlugin>> contributed;
    private volatile Map<String, StrategyPlugin> plugins;

    @Inject
    public StrategyPluginRegistry(Supplier<List<StrategyPlugin>> contributed) {
        this.contributed = contributed;
    }

    private Map<String, StrategyPlugin> plugins() {
        Map<String, StrategyPlugin> snapshot = plugins;
        if (snapshot != null) return snapshot;
        synchronized (this) {
            if (plugins == null) {
                var map = new LinkedHashMap<String, StrategyPlugin>();
                for (var plugin : contributed.get()) {
                    if (plugin == null || plugin.id() == null || plugin.id().isBlank()) {
                        throw new IllegalArgumentException("Strategy plugin id is required");
                    }
                    if (map.putIfAbsent(plugin.id(), plugin) != null) {
                        throw new IllegalArgumentException("Duplicate strategy plugin: " + plugin.id());
                    }
                }
                plugins = Map.copyOf(map);
            }
            return plugins;
        }
    }

    public List<StrategyPlugin> all() { return List.copyOf(plugins().values()); }

    public StrategyPlugin require(String id) {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("strategy id required");
        var plugin = plugins().get(id);
        if (plugin == null) throw new IllegalArgumentException("Unknown strategy plugin: " + id);
        return plugin;
    }
}
