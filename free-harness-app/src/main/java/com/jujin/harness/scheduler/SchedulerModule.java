package com.jujin.harness.scheduler;

import com.jujin.harness.analysis.BatchDiagnosisService;
import com.jujin.harness.analyst.AnalyseGraph;
import com.jujin.harness.analyst.store.DiagnosisStoreV2;
import com.jujin.harness.backtest.BacktestConfig;
import com.jujin.harness.backtest.BacktestEngine;
import com.jujin.harness.backtest.BacktestSerializer;
import com.jujin.harness.strategy.runtime.KlineMarketDataAccess;
import com.jujin.harness.backtest.PortfolioManager;
import com.jujin.harness.backtest.StrategyPluginRegistry;
import com.jujin.harness.strategy.runtime.ScoringSignalProvider;
import com.jujin.harness.strategy.runtime.StrategyDescriptor;
import com.jujin.harness.data.db.DataCollector;
import com.jujin.harness.data.db.FinDataStore;
import com.jujin.harness.data.db.IndexKLineCollector;
import com.jujin.harness.data.db.KlineStore;
import com.jujin.harness.data.db.SectorCollector;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.service.FundamentalsRefreshService;
import com.jujin.harness.data.service.SectorDerivedService;
import com.jujin.harness.data.service.StockInfoIndex;
import com.jujin.harness.data.service.WatchlistStore;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalTime;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Unified scheduler — single daemon thread, 5 daily cron-like tasks.
 *
 * <pre>
 * 09:00  pre_market     盘前数据刷新
 * 15:30  data_collect   收盘采集 (K线+板块+基本面)
 * 17:00  auto_diag      自动诊股
 * 20:30  batch_score    批量评分
 * 06:00  auto_reflect   记忆反思
 * </pre>
 */
public final class SchedulerModule implements ModuleEx {

    private static final Logger LOG = LoggerFactory.getLogger(SchedulerModule.class);

    /** Shared task status — visible to status route + persisted to disk. */
    static final Map<String, String> taskStatus = new ConcurrentHashMap<>();
    static volatile Container container;
    private static Path stateFile;

    private static long minutesUntil(int h, int m) {
        var now = LocalTime.now();
        long target = h * 60L + m;
        long current = now.getHour() * 60L + now.getMinute();
        long delay = target - current;
        return delay <= 0 ? delay + 24 * 60 : delay;
    }

    @Override
    public void bind(Binder b) {

        b.contribute(RuntimeHook.class).add("scheduler", new RuntimeHook() {
            private ScheduledExecutorService exec;

            @Override public void start(Container c) {
                container = c;
                stateFile = Path.of(System.getProperty("user.home"),
                    ".free-harness/runtime/scheduler.json");
                loadState();

                exec = Executors.newSingleThreadScheduledExecutor(r -> {
                    var t = new Thread(r, "jujin-scheduler");
                    t.setDaemon(true);
                    return t;
                });

                schedule(c, "data_collect",  minutesUntil(15, 30), () -> collect(c));
                schedule(c, "auto_diag",     minutesUntil(17, 0),  () -> diagnose(c));
                schedule(c, "batch_score",   minutesUntil(20, 30), () -> batchScore(c));
                schedule(c, "auto_reflect",   minutesUntil(6, 0),   () -> reflect(c));
                schedule(c, "pre_market",    minutesUntil(9, 0),   () -> preMarket(c));
                schedule(c, "cleanup",       minutesUntil(4, 0),   () -> { cleanupOldOutputs(); backupDatabase(); });

                LOG.info("Scheduler started: 6 tasks registered");
                taskStatus.put("_status", "running");
                taskStatus.put("_since", Instant.now().toString());
                saveState();
            }

            @Override public void stop(Container c) {
                if (exec != null) exec.shutdownNow();
                taskStatus.put("_status", "stopped");
            }

            private void schedule(Container c, String name, long delayMinutes, Runnable task) {
                taskStatus.put(name, "scheduled in " + delayMinutes + " min");
                saveState();
                exec.scheduleAtFixedRate(() -> {
                    try {
                        task.run();
                        taskStatus.put(name, "ok @" + LocalTime.now().truncatedTo(java.time.temporal.ChronoUnit.MINUTES));
                    } catch (Exception e) {
                        LOG.warn("[scheduler] {} failed: {}", name, e.getMessage());
                        taskStatus.put(name, "error: " + e.getMessage());
                    }
                    saveState();
                }, delayMinutes, 24 * 60, TimeUnit.MINUTES);
            }
        });

        // Status route
        b.contribute(Route.class).add(
            Route.get("/api/scheduler/status", ctx -> {
                var m = new LinkedHashMap<>(taskStatus);
                ctx.sendJson(200, m);
            })
        );
        // Manual trigger route
        b.contribute(Route.class).add(
            Route.post("/api/scheduler/trigger/{name}", ctx -> {
                var name = ctx.pathVar("name").orElse("");
                if (name.isBlank()) {
                    ctx.sendJson(400, Map.of("error", "missing task name"));
                    return;
                }
                ctx.sendJson(202, Map.of("triggered", name));
                LOG.info("Manual trigger requested: {} (container={})", name, container != null);
                if (container == null) {
                    taskStatus.put(name, "error: container not ready");
                    return;
                }
                Thread.ofVirtual().name("trigger-" + name).start(() -> {
                    try {
                        runTask(name);
                        taskStatus.put(name, "manual-ok @" + LocalTime.now().truncatedTo(java.time.temporal.ChronoUnit.MINUTES));
                        saveState();
                    } catch (Exception e) {
                        taskStatus.put(name, "manual-error: " + e.getMessage());
                        LOG.warn("Manual trigger {} failed: {}", name, e.getMessage());
                    }
                });
            })
        );
    }

    // ── task bodies ──────────────────────────────────────────

    static void collect(Container c) {
        var col = c.get(DataCollector.class);
        var sec = c.get(SectorCollector.class);
        var derived = c.get(SectorDerivedService.class);
        var refresh = c.get(FundamentalsRefreshService.class);
        var wl = c.get(WatchlistStore.class);

        // Benchmark index K-lines — 独立虚拟线程先行拉取（指数仅几只，
        // 不该被全市场采集串行拖死）；失败不影响主采集
        var ix = new java.util.concurrent.atomic.AtomicInteger();
        Thread.ofVirtual().name("index-collect").start(() -> {
            try {
                ix.set(c.get(IndexKLineCollector.class).collectAll());
            } catch (Exception e) {
                LOG.warn("Index collect failed: {}", e.getMessage());
            }
        });

        int n = col.collectAll(); // full market, incremental (only stale stocks)
        int s = sec.collectAll();
        if (s == 0) s = derived.deriveAndStore();
        var stocks = wl.load(Market.CN);
        // V3-D: 事件驱动因子维护 — 自选股 corporate-actions 事件→本地重建因子
        // （零 qfq 行情请求；异步不阻塞主采集；hithink 2s 限流自控）
        var evCodes = new java.util.ArrayList<>(stocks);
        Thread.ofVirtual().name("event-sync").start(() -> {
            try {
                var es = c.get(com.jujin.harness.data.db.CorporateEventSyncService.class);
                int done = 0;
                for (String code : evCodes) done += es.syncFromHithink(code);
                LOG.info("Event factor sync: {} watchlist codes processed", evCodes.size());
            } catch (Exception e) {
                LOG.warn("Event factor sync failed: {}", e.getMessage());
            }
        });
        refresh.resetBatch();
        for (String code : stocks) refresh.ensureFresh(code);
        LOG.info("Daily collect: {} K-line + {} sectors + {} fundamentals + {} index bars",
            n, s, stocks.size(), ix.get());
    }

    static void diagnose(Container c) {
        var g = c.get(AnalyseGraph.class);
        var store = c.get(DiagnosisStoreV2.class);
        var stocks = c.get(WatchlistStore.class).load(Market.CN);
        for (String code : stocks) {
            try { store.save(g.diagnoseLight(code, Market.CN), Market.CN, "value"); }
            catch (Exception ignored) {}
        }
    }

    static void batchScore(Container c) {
        var svc = c.get(BatchDiagnosisService.class);
        if (!svc.isRunning()) svc.run();
        LOG.info("Batch scoring triggered");
    }

    static void reflect(Container c) {
        c.get(AnalyseGraph.class).resolveAllPending();
    }

    static void preMarket(Container c) {
        var refresh = c.get(FundamentalsRefreshService.class);
        var wl = c.get(WatchlistStore.class);
        refresh.resetBatch();
        var stocks = wl.load(Market.CN);
        for (String code : stocks) refresh.ensureFresh(code);
        LOG.info("Pre-market refresh: {} stocks", stocks.size());
    }

    static void backupDatabase() {
        var storeDir = Path.of(System.getProperty("user.home"), ".free-harness/store/sqlite");
        var dbFile = storeDir.resolve("freeway.db");
        var backupDir = Path.of(System.getProperty("user.home"),
            ".free-harness/db/backup");
        try {
            if (!Files.exists(dbFile)) return;
            // SQLite WAL 模式：先 checkpoint 收拢主文件，再整体拷贝
            try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
                try (var st = conn.createStatement()) { st.execute("PRAGMA wal_checkpoint(TRUNCATE)"); }
            }
            Files.createDirectories(backupDir);
            var ts = java.time.LocalDate.now().toString();
            var backup = backupDir.resolve("fundamentals-" + ts + ".db");
            if (!Files.exists(backup)) {
                Files.copy(dbFile, backup);
                LOG.info("SQLite backup: {}", backup.getFileName());
                // Keep last 7 backups
                try (var files = Files.list(backupDir)) {
                    var sorted = files.sorted(java.util.Comparator.reverseOrder()).toList();
                    for (int i = 7; i < sorted.size(); i++) {
                        try { Files.delete(sorted.get(i)); } catch (IOException ignored) {}
                    }
                }
            }
        } catch (Exception e) { LOG.warn("H2 backup failed: {}", e.getMessage()); }
    }

    static void cleanupOldOutputs() {
        var base = Path.of(System.getProperty("user.home"), ".free-harness", "outputs");
        try {
            if (!Files.exists(base)) return;
            var cutoff = java.time.LocalDate.now().minusDays(30);
            // Clean old backtest files
            var btDir = base.resolve("backtest");
            if (Files.exists(btDir)) {
                try (var files = Files.list(btDir)) {
                    files.forEach(f -> {
                        try {
                            if (Files.getLastModifiedTime(f).toInstant()
                                    .isBefore(java.time.Instant.now().minus(java.time.Duration.ofDays(30)))) {
                                Files.delete(f);
                            }
                        } catch (IOException ignored) {}
                    });
                }
            }
            // Clean old batch dirs
            var batchDir = base.resolve("batch");
            if (Files.exists(batchDir)) {
                try (var files = Files.list(batchDir)) {
                    for (var f : (Iterable<Path>) files::iterator) {
                        try {
                            var name = f.getFileName().toString();
                            if (name.equals("latest")) continue;
                            var date = java.time.LocalDate.parse(name);
                            if (date.isBefore(cutoff)) {
                                try (var inner = Files.list(f)) { inner.forEach(p -> { try { Files.delete(p); } catch (IOException ignored) {} }); }
                                Files.delete(f);
                            }
                        } catch (Exception ignored) {}
                    }
                }
            }
            // 评分缓存：仅按当前版本淘汰（历史分数是回测资产，不做时间清理）
            try {
                int n = ScoringSignalProvider.cleanupStaleScoreCaches();
                if (n > 0) LOG.info("Score-cache cleanup: removed {} stale files", n);
            } catch (Exception ignored) {}
            // 每日荐股：可重算，30 天自然过期
            var recDir = base.resolve("recommendations");
            if (Files.exists(recDir)) {
                try (var files = Files.list(recDir)) {
                    files.forEach(f -> {
                        try {
                            if (Files.getLastModifiedTime(f).toInstant()
                                    .isBefore(java.time.Instant.now().minus(java.time.Duration.ofDays(30)))) {
                                Files.delete(f);
                            }
                        } catch (IOException ignored) {}
                    });
                }
            }
            LOG.info("Output cleanup complete");
        } catch (IOException e) { LOG.warn("Cleanup failed: {}", e.getMessage()); }
    }

    // ── state persistence ─────────────────────────────────

    /** 运行 MOMENTUM 全量回测（2025-01-01 → 2026-07-24）。 */
    static void runBacktest(Container c) {
        LOG.info("Scheduler backtest starting: 2025-01-01 → 2026-07-24");
        var engine = c.get(BacktestEngine.class);
        var marketData = c.get(KlineMarketDataAccess.class);
        var serializer = c.get(BacktestSerializer.class);
        var stockInfoIndex = c.get(StockInfoIndex.class);
        var factorEngine = c.get(FactorEngine.class);
        var klineStore = c.get(KlineStore.class);
        var finDataStore = c.get(FinDataStore.class);
        var sectorHeatService = c.get(SectorHeatService.class);
        var registry = c.get(StrategyPluginRegistry.class);

        // 策略构造/默认参数收敛到插件; 宿主只依赖 StrategyDescriptor
        var descriptor = (StrategyDescriptor) registry.require("momentum");
        var tradingStrategy = descriptor.createStrategy();
        var config = new BacktestConfig(
            java.time.LocalDate.of(2025, 1, 1),
            java.time.LocalDate.of(2026, 7, 24),
            1_000_000, descriptor.benchmarkCode(), 0);
        // 定时任务保持原行为: 顺序评分路径(无批量管道)
        var provider = new ScoringSignalProvider(tradingStrategy, stockInfoIndex,
            factorEngine, klineStore, finDataStore, sectorHeatService);
        var portfolio = new PortfolioManager(config.initialCapital(),
            descriptor.singleMaxPct() / 100.0,
            descriptor.cashBufferPct() / 100.0,
            false, null,
            descriptor.pyramid());
        var result = engine.runPipelined(config, provider, marketData, portfolio, null);
        serializer.persist(result);
        var m = result.metrics();
        LOG.info("Scheduler backtest done: return={:.2f}% sharpe={:.2f} drawdown={:.2f}% trades={}",
            m.totalReturn() * 100, m.sharpe(), m.maxDrawdown() * 100, m.totalTrades());
    }

    static void runTask(String name) {
        var c = container;
        if (c == null) throw new IllegalStateException("container not ready");
        switch (name) {
            case "data_collect" -> collect(c);
            case "auto_diag"    -> diagnose(c);
            case "batch_score"  -> batchScore(c);
            case "auto_reflect" -> reflect(c);
            case "pre_market"   -> preMarket(c);
            case "cleanup"      -> { cleanupOldOutputs(); backupDatabase(); }
            case "run_backtest" -> runBacktest(c);
            default -> throw new IllegalArgumentException("Unknown task: " + name);
        }
    }

    static void saveState() {
        try {
            Files.writeString(stateFile, JsonUtils.stringify(new LinkedHashMap<>(taskStatus)));
        } catch (Exception e) { /* best-effort */ }
    }

    static void loadState() {
        try {
            if (Files.exists(stateFile)) {
                var obj = JsonUtils.parseObject(Files.readString(stateFile));
                if (obj != null) {
                    for (String k : obj.keySet()) taskStatus.put(k, obj.getString(k));
                }
            }
        } catch (IOException e) { /* fresh start */ }
    }
}
