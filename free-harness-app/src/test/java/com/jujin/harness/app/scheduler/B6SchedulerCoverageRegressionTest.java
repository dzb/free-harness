package com.jujin.harness.app.scheduler;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.ioc.Container;
import com.jujin.harness.backtest.engine.BacktestEngine;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.plugin.StrategyPluginRegistry;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.backtest.report.BacktestResultWriter;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.UniverseHistoryStore;
import com.jujin.harness.strategy.BatchFactorPipeline;
import com.jujin.harness.strategy.FactorCache;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.harness.strategy.StockFactors;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.adapter.KLineMarketDataAccess;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;
import com.jujin.harness.strategy.momentum.MomentumPlugin;
import com.jujin.harness.strategy.plugin.StrategyProvider;
import com.jujin.harness.strategy.policy.TradingStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** A5 SchedulerModule.runBacktest：走 descriptor.createScoringProvider 并附加 universeCoverage。 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class B6SchedulerCoverageRegressionTest {

    private static final List<String> KEYS = List.of(
        "harness.app.dir", "harness.data.dir", "harness.runtime.dir",
        "harness.config.dir", "harness.log.dir");

    @TempDir
    Path dir;

    private final Map<String, String> oldProps = new LinkedHashMap<>();
    private Database db;

    @BeforeEach
    void setUp() throws Exception {
        for (String k : KEYS) oldProps.put(k, System.getProperty(k));
        System.setProperty("harness.app.dir", dir.resolve("app").toString());
        System.setProperty("harness.data.dir", dir.resolve("data").toString());
        System.setProperty("harness.runtime.dir", dir.resolve("runtime").toString());
        System.setProperty("harness.config.dir", dir.resolve("config").toString());
        System.setProperty("harness.log.dir", dir.resolve("logs").toString());
        Files.createDirectories(DataLayout.cacheDir());
        db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + dir.resolve("sched.db") + "?busy_timeout=10000", "sa", ""));
    }

    @AfterEach
    void tearDown() {
        FactorCache.GLOBAL.clear();
        if (db != null) db.close();
        for (var e : oldProps.entrySet()) {
            if (e.getValue() == null) System.clearProperty(e.getKey());
            else System.setProperty(e.getKey(), e.getValue());
        }
    }

    private static final class SpyMomentumProvider implements StrategyProvider {
        private final MomentumPlugin delegate;
        volatile boolean createScoringProviderCalled;
        SpyMomentumProvider(MomentumPlugin delegate) { this.delegate = delegate; }
        @Override public String id() { return "momentum"; }
        @Override public String name() { return delegate.name(); }
        @Override public String benchmarkCode() { return delegate.benchmarkCode(); }
        @Override public TradingStrategy createStrategy() { return delegate.createStrategy(); }
        @Override public double singleMaxPct() { return delegate.singleMaxPct(); }
        @Override public double cashBufferPct() { return delegate.cashBufferPct(); }
        @Override public boolean contrarian() { return delegate.contrarian(); }
        @Override public BacktestPortfolio.PyramidParams pyramid() { return delegate.pyramid(); }
        @Override public ScoringSignalProvider createScoringProvider(TradingStrategy strategy) {
            createScoringProviderCalled = true;
            return delegate.createScoringProvider(strategy);
        }
    }

    @Test
    void schedulerBacktestUsesDescriptorProviderAndPersistsUniverseCoverage() throws Exception {
        var factorStore = new AdjustmentFactorStore(db);
        var kline = new KLineStore(db, factorStore);
        var fin = new FundamentalsStore(db);
        var indexStore = new IndexKLineStore(db);
        // 基准数据覆盖 scheduler 运行区间 2025-01-01 → 2026-07-24 及其 d-1 前置窗口。
        var bench = new ArrayList<KLineBar>();
        for (LocalDate d = LocalDate.of(2024, 1, 1);
             !d.isAfter(LocalDate.of(2026, 7, 24)); d = d.plusDays(1)) {
            BigDecimal p = new BigDecimal("100.0000");
            bench.add(new IndexKLineStore.Bar(d, p, p, p, p, 1_000_000L));
        }
        indexStore.upsert("SH000905", bench);

        var universe = new UniverseHistoryStore(db);
        // 仅首日快照 → scheduler 硬编码区间 2025-01-01→2026-07-24 的覆盖应为 PARTIAL。
        universe.snapshot(LocalDate.of(2025, 1, 1),
            new LinkedHashMap<>(Map.of("600001", "甲")));
        var index = new StockInfoIndex(null, universe);
        var sector = new SectorHeatService();
        var news = new NewsCache(dir.resolve("cache"));
        var flow = new FundFlowCache(dir.resolve("cache"));
        var factorEngine = new FactorEngine(kline, fin, flow, news, sector, null, null);
        var marketData = new KLineMarketDataAccess(kline, indexStore, index, sector);
        var plugin = new MomentumPlugin(index, factorEngine, kline, fin, sector, null, null);
        var spy = new SpyMomentumProvider(plugin);
        var registry = new StrategyPluginRegistry(() -> List.of(spy));
        Path dataRoot = dir.resolve("data");
        var serializer = new BacktestResultWriter(dataRoot);
        var engine = new BacktestEngine();

        var bindings = new LinkedHashMap<Class<?>, Object>();
        bindings.put(BacktestEngine.class, engine);
        bindings.put(KLineMarketDataAccess.class, marketData);
        bindings.put(BacktestResultWriter.class, serializer);
        bindings.put(StockInfoIndex.class, index);
        bindings.put(FactorEngine.class, factorEngine);
        bindings.put(KLineStore.class, kline);
        bindings.put(FundamentalsStore.class, fin);
        bindings.put(SectorHeatService.class, sector);
        bindings.put(StrategyPluginRegistry.class, registry);
        bindings.put(UniverseHistoryStore.class, universe);
        Container container = (Container) Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[]{Container.class},
            (proxy, method, args) -> {
                if ("get".equals(method.getName()) && args != null && args.length >= 1
                        && args[0] instanceof Class<?> clazz) {
                    return bindings.get(clazz);
                }
                if ("close".equals(method.getName())) return null;
                throw new UnsupportedOperationException(method.toString());
            });

        // 硬编码 2025-01-01→2026-07-24；空股票上下文 + 完整基准数据使真实 engine 可跑完。
        assertDoesNotThrow(() -> SchedulerModule.runBacktest(container));
        assertTrue(spy.createScoringProviderCalled,
            "SchedulerModule.runBacktest 必须走 descriptor.createScoringProvider（不能 new 具体 provider）");

        Path outRoot = dataRoot.resolve("outputs/backtest");
        Path persisted = null;
        if (Files.isDirectory(outRoot)) {
            try (var walk = Files.walk(outRoot)) {
                persisted = walk.filter(p -> p.toString().endsWith(".json"))
                    .filter(Files::isRegularFile).findFirst().orElse(null);
            }
        }
        assertNotNull(persisted, "runBacktest 应持久化 BacktestResult JSON: " + outRoot);
        var json = JsonUtils.parseObject(Files.readString(persisted));
        assertNotNull(json);
        var cov = json.getObject("universeCoverage");
        assertNotNull(cov, "持久化结果应含 universeCoverage");
        var expected = universe.coverage(LocalDate.of(2025, 1, 1),
            LocalDate.of(2026, 7, 24));
        assertEquals(expected.status().name(), cov.getString("status"),
            "scheduler 结果应附加 UniverseHistoryStore.coverage: " + cov);
        assertEquals("PARTIAL", cov.getString("status"));
        assertEquals("2025-01-01", cov.getString("firstSnapshot"));
    }
}
