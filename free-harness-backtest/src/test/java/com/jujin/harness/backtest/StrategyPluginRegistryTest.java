package com.jujin.harness.backtest;
import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.plugin.BacktestAssembly;
import com.jujin.harness.backtest.plugin.StrategyPlugin;
import com.jujin.harness.backtest.plugin.StrategyPluginRegistry;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;


class StrategyPluginRegistryTest {

    @Test
    void registryIndexesContributedPluginsById() {
        var plugin = new TestPlugin("example.test");
        var registry = new StrategyPluginRegistry(() -> List.of(plugin));
        assertEquals(plugin, registry.require("example.test"));
        assertEquals(1, registry.all().size());
    }

    @Test
    void duplicatePluginIdsAreRejected() {
        // 2.0.0：校验惰性化（Supplier 首读时执行）——构造不抛，消费才抛
        assertThrows(IllegalArgumentException.class,
            () -> new StrategyPluginRegistry(() -> List.of(
                new TestPlugin("duplicate"), new TestPlugin("duplicate"))).all());
    }

    private static final class TestPlugin implements StrategyPlugin {
        private final String id;

        private TestPlugin(String id) { this.id = id; }

        @Override public String id() { return id; }
        @Override public String name() { return id; }
        @Override public String benchmarkCode() { return "SH000905"; }
        @Override public BacktestAssembly create(BacktestConfig config, MarketDataAccess marketData) {
            throw new UnsupportedOperationException();
        }
    }
}
