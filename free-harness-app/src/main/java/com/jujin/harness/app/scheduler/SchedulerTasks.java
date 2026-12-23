package com.jujin.harness.app.scheduler;

import com.jujin.harness.market.collector.CorporateEventSyncService;
import com.jujin.harness.app.backtest.ParameterCalibrationService;
import com.jujin.harness.app.diagnosis.DiagnosisRunService;
import com.jujin.harness.backtest.report.BacktestResultWriter;
import com.jujin.harness.app.diagnosis.BatchDiagnosisService;
import com.jujin.harness.diagnosis.DiagnosisGraph;
import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.guard.BacktestGuard;
import com.jujin.harness.backtest.engine.BacktestEngine;
import com.jujin.harness.strategy.adapter.KLineMarketDataAccess;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.backtest.plugin.StrategyPluginRegistry;
import com.jujin.harness.strategy.adapter.ScoringSignalProvider;
import com.jujin.harness.strategy.plugin.StrategyProvider;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.collector.DataCollector;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.collector.IndexKLineCollector;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.collector.SectorCollector;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.service.FundamentalsRefreshService;
import com.jujin.harness.market.service.SectorDerivedService;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Scheduler task bodies, separated from the timing/registration module. */
final class SchedulerTasks {

    private static final Logger LOG = LoggerFactory.getLogger(SchedulerTasks.class);

    // ── task bodies ──────────────────────────────────────────

    /** 维度预热上限（新闻源限流下自选并集通常远小于此）。 */
    private static final int DIMENSION_WARM_MAX = 200;

    /**
     * 每日采集 — 与回测互斥（同一份 SQLite，跨线程事务会让回测查询被拒）。
     * 回测/面板构建在跑时最多等 30 分钟；仍占用则本轮让路并记日志。
     */
    static void collect(Container c) {
        if (BacktestGuard.isRunning() || BacktestGuard.isBacktestPending()) {
            LOG.info("[scheduler] 采集让路：回测进行中或正在等待，最多等 30 分钟");
        }
        if (!BacktestGuard.beginCollection(Duration.ofMinutes(30))) {
            LOG.warn("[scheduler] 采集让路失败：回测/另一采集仍占用，本轮跳过");
            return;
        }
        try {
            collectBody(c);
        } finally {
            BacktestGuard.endCollection();
        }
    }

    private static void collectBody(Container c) {
        var col = c.get(DataCollector.class);
        var sec = c.get(SectorCollector.class);
        var derived = c.get(SectorDerivedService.class);
        var refresh = c.get(FundamentalsRefreshService.class);
        var accounts = c.get(AccountStore.class);

        // Benchmark index K-lines — 独立虚拟线程先行拉取（指数仅几只，
        // 不该被全市场采集串行拖死）；失败不影响主采集
        var ix = new java.util.concurrent.atomic.AtomicInteger();
        var indexThread = Thread.ofVirtual().name("index-collect").start(() -> {
            try {
                ix.set(c.get(IndexKLineCollector.class).collectAll());
            } catch (Exception e) {
                LOG.warn("Index collect failed: {}", e.getMessage());
            }
        });

        int n = col.collectAll(); // full market, incremental (only stale stocks)
        int s = sec.collectAll();
        if (s == 0) s = derived.deriveAndStore();
        var stocks = accounts.universe();
        // V3-D: 事件驱动因子维护 — 采集域 corporate-actions 事件→本地重建因子
        // （零 qfq 行情请求；异步不阻塞主采集；hithink 2s 限流自控）
        var evCodes = new java.util.ArrayList<>(stocks);
        Thread.ofVirtual().name("event-sync").start(() -> {
            // 事件同步同样读库/重建因子：与回测互斥，等主采集/回测让出后再占位
            if (!BacktestGuard.beginCollection(Duration.ofMinutes(30))) {
                LOG.warn("Event factor sync skipped: 回测/采集占用");
                return;
            }
            try {
                var es = c.get(com.jujin.harness.market.collector.CorporateEventSyncService.class);
                int done = 0;
                for (String code : evCodes) done += es.syncFromHithink(code);
                LOG.info("Event factor sync: {} watchlist codes processed", evCodes.size());
                if (done > 0) {
                    // 复权因子被重写 → 历史前复权价变化 → 旧因子面板失效
                    var rev = com.jujin.harness.kernel.FactorPanelRevision.bump(
                        com.jujin.harness.kernel.DataLayout.runtimeDir());
                    LOG.info("Factor panel revision bumped to {} ({} factor rows rewritten)",
                        rev, done);
                }
            } catch (Exception e) {
                LOG.warn("Event factor sync failed: {}", e.getMessage());
            } finally {
                BacktestGuard.endCollection();
            }
        });
        refresh.resetBatch();
        for (String code : stocks) refresh.ensureFresh(code);
        // 新闻/资金流预热：这两个维度此前只在诊断按需读取时才被动填充——未被访问过的
        // 股票缓存永远是空的（readiness 实测 news 13/5533、flowFresh 3）。
        // 范围 = 全账户自选并集（诊断面真正消费的集合），上限 DIMENSION_WARM_MAX；
        // 新闻走 DataFeed 单 topic 12s 预算 × 限流，全市场不可行。
        // 异步跑（不阻塞主采集收尾）；相位内已有"当日已补则跳过"守卫。
        var warmCodes = new java.util.LinkedHashSet<String>();
        for (var acct : accounts.accounts())
            warmCodes.addAll(accounts.watchlist(acct.id()));
        var warmList = warmCodes.stream().limit(DIMENSION_WARM_MAX).toList();
        if (!warmList.isEmpty()) {
            Thread.ofVirtual().name("dimension-warm").start(() -> {
                // 维度预热写 news/fundflow：与回测互斥，避免跨线程事务拒掉回测查询
                if (!BacktestGuard.beginCollection(Duration.ofMinutes(30))) {
                    LOG.warn("Dimension warm skipped: 回测/采集占用");
                    return;
                }
                try {
                    var bf = c.get(com.jujin.harness.market.collector.DataBackfillService.class);
                    var prog = bf.backfill(java.util.Set.of("news", "fundflow"), warmList);
                    LOG.info("Dimension warm done: phases={} codes={}", prog.phases.keySet(), warmList.size());
                } catch (Exception e) {
                    LOG.warn("Dimension warm failed: {}", e.getMessage());
                } finally {
                    BacktestGuard.endCollection();
                }
            });
        }
        // 收敛指数线程再记日志 — 旧实现读未 join 线程的计数，日志恒报 0（F-7）
        try {
            indexThread.join(TimeUnit.MINUTES.toMillis(5));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        LOG.info("Daily collect: {} K-line + {} sectors + {} fundamentals + {} index bars",
            n, s, stocks.size(), ix.get());
        snapshotUniverse(c);
    }

    /** 每日/启动后记录宇宙快照（名称 + ST）；失败不影响主任务。 */
    private static void snapshotUniverse(Container c) {
        try {
            c.get(com.jujin.harness.market.service.UniverseSnapshotService.class).snapshotNow();
        } catch (Exception e) {
            LOG.warn("Universe snapshot skipped: {}", e.getMessage());
        }
    }

    /** 逐账户自动诊断：每账户用自己的风格跑自己的自选（多账户核心语义）。 */
    static void diagnose(Container c) {
        var runService = c.get(com.jujin.harness.app.diagnosis.DiagnosisRunService.class);
        var accounts = c.get(AccountStore.class);
        int ok = 0, failed = 0;
        for (var acct : accounts.accounts()) {
            String styleId = acct.investStyle();
            var style = com.jujin.harness.diagnosis.InvestStyleProfile.of(styleId);
            for (String code : accounts.watchlist(acct.id())) {
                try {
                    // 与交互诊断同一条流水线（含 single-flight：撞车抛 InFlight → 计入 skip）
                    runService.run(new com.jujin.harness.app.diagnosis.DiagnosisRunService.Request(
                        Market.CN, code, style, "light", acct.id(), null, null, false));
                    ok++;
                } catch (com.jujin.harness.app.diagnosis.DiagnosisRunService.InFlightException e) {
                    failed++;
                } catch (Exception e) {
                    failed++;
                    LOG.warn("auto_diag[{}] failed for {}: {}", acct.id(), code,
                        DataUtils.errorMessage(e));
                }
            }
        }
        LOG.info("Auto diagnosis: {} ok, {} failed/skipped", ok, failed);
    }

    static void batchScore(Container c) {
        // 标定运行期经 System.setProperty 全局改 value.* 旋钮（分钟级窗口）——
        // 并发批量评分会读到实验值，跳过本轮（审计 P1-3）
        var cal = c.get(com.jujin.harness.app.backtest.ParameterCalibrationService.class);
        if (cal.isRunning()) {
            LOG.warn("Batch scoring skipped — calibration in flight (global value.* knobs mutating)");
            c.get(SchedulerState.class).putStatus("batch_score", "skipped: calibration running");
            return;
        }
        var svc = c.get(BatchDiagnosisService.class);
        if (!svc.isRunning()) svc.run();
        LOG.info("Batch scoring triggered");
    }

    static void reflect(Container c) {
        // 各步独立 catch（审计 P1：一步失败不打死当天其余记忆工作）
        try { c.get(DiagnosisGraph.class).resolveAllPending(); }
        catch (Exception e) { LOG.error("reflect resolveAllPending failed: {}", e.getMessage()); }
        try {
            // C1（经验闭环）：矛盾复盘提炼 → 长期记忆 pattern（agent-autonomy-design §3.1）
            c.get(com.jujin.harness.diagnosis.experience.ExperienceLoop.class).reflectContradictions();
        } catch (Exception e) { LOG.error("reflect contradictions failed: {}", e.getMessage()); }
        try {
            // M2（memory-design §3）：L1 闲置会话扫荡（>12h 未活跃）+ L2 digest 升格
            var cons = c.get(com.jujin.harness.app.chat.SessionConsolidator.class);
            cons.consolidateIdle(420, 10);   // 06:00 - 7h = 覆盖前一晚 23:00 起（盘后时段）
            cons.upgradeDigests();
        } catch (Exception e) { LOG.error("reflect consolidation failed: {}", e.getMessage()); }
    }

    /** C2（经验闭环）：验证单巡检——价格/语义条件结算 + 记忆 + 持仓通知。 */
    static void invalidationCheck(Container c) {
        c.get(com.jujin.harness.diagnosis.experience.ExperienceLoop.class).checkInvalidations();
    }

    static void preMarket(Container c) {
        // 官方交易日历每日重同步(全量替换覆盖层, 审计 19) — 常驻进程的未来交易日不再只剩静态表
        try {
            c.get(com.jujin.harness.market.HiThinkCalendarSync.class).syncQuietly();
        } catch (Exception e) {
            LOG.warn("calendar resync skipped: {}", DataUtils.errorMessage(e));
        }
        var refresh = c.get(FundamentalsRefreshService.class);
        var accounts = c.get(AccountStore.class);
        refresh.resetBatch();
        var stocks = accounts.universe();
        for (String code : stocks) refresh.ensureFresh(code);
        LOG.info("Pre-market refresh: {} stocks", stocks.size());
        snapshotUniverse(c);
    }

    /** 清理过期记忆（TTL 到期的 stock/pattern/digest 条目）。 */
    static void purgeExpiredMemories(Container c) {
        try {
            int n = c.get(com.jujin.harness.infra.memory.MemoryStore.class).purgeExpired();
            if (n > 0) LOG.info("Expired memory purge: {} rows removed", n);
        } catch (Exception e) { LOG.warn("Memory purge failed: {}", e.getMessage()); }
    }

    /** 因子面板清理（每日 cleanup 顺带）：旧版本/旧修订/超限最旧日期。 */
    static void cleanupFactorPanels(Container c) {
        try {
            long maxBytes = Long.getLong("factor.panel.maxBytes", 5L * 1024 * 1024 * 1024);
            c.get(com.jujin.harness.strategy.BatchFactorPipeline.class).cleanupPanels(maxBytes);
        } catch (Exception e) {
            LOG.warn("Factor panel cleanup failed: {}", e.getMessage());
        }
    }

    static void cleanupOldOutputs() {
        var base = com.jujin.harness.kernel.DataLayout.outputsDir();
        try {
            if (!Files.exists(base)) return;
            var cutoff = java.time.LocalDate.now(com.jujin.harness.market.TimeUtils.CN_ZONE).minusDays(30);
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
                int n = com.jujin.harness.strategy.adapter.ScoreCacheStore.cleanupStaleScoreCaches();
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
        if (!BacktestGuard.begin()) {
            LOG.warn("run_backtest skipped — 回测已在运行（single-flight）");
            return;
        }
        LOG.info("Scheduler backtest starting: 2025-01-01 → 2026-07-24");
        var engine = c.get(BacktestEngine.class);
        var marketData = c.get(KLineMarketDataAccess.class);
        var serializer = c.get(BacktestResultWriter.class);
        var stockInfoIndex = c.get(StockInfoIndex.class);
        var factorEngine = c.get(FactorEngine.class);
        var klineStore = c.get(KLineStore.class);
        var finDataStore = c.get(FundamentalsStore.class);
        var sectorHeatService = c.get(SectorHeatService.class);
        var registry = c.get(StrategyPluginRegistry.class);

        // 策略构造/默认参数收敛到插件; 宿主只依赖 StrategyProvider
        var descriptor = (StrategyProvider) registry.require("momentum");
        double maxDrawdown = com.jujin.harness.market.CalibrationSettings.num(
            "backtest.maxDrawdownPct",
            com.jujin.harness.backtest.engine.BacktestConfig.DEFAULT_MAX_DRAWDOWN_PCT);
        if (maxDrawdown > 1) maxDrawdown /= 100.0;
        LOG.info("Scheduler backtest stop policy: maxDrawdown={}", maxDrawdown);
        var config = new BacktestConfig(
            java.time.LocalDate.of(2025, 1, 1),
            java.time.LocalDate.of(2026, 7, 24),
            1_000_000, descriptor.benchmarkCode(), 0, maxDrawdown);
        var plan = com.jujin.harness.strategy.plugin.StrategyPlanFactory.build(descriptor, config,
            com.jujin.harness.strategy.plugin.StrategyPlanOptions.defaults());
        var provider = plan.signalProvider();
        var portfolio = plan.portfolio();
        try {
            var result = engine.runPipelined(config, provider, marketData, portfolio, null);
            var fundStore = c.get(com.jujin.harness.market.store.FundamentalsStore.class);
            if (fundStore != null) {
                result = result.withDataAccessMetrics(java.util.Map.of(
                    "fundamentalsReplay", fundStore.replayCoverage().toJson()));
            }
            var uhStore = c.get(com.jujin.harness.market.store.UniverseHistoryStore.class);
            if (uhStore != null) {
                result = result.withUniverseCoverage(
                    uhStore.coverage(config.startDate(), config.endDate()));
            }
            serializer.persist(result);
            var m = result.metrics();
            LOG.info("Scheduler backtest done: return={}%% sharpe={} drawdown={}%% trades={}",
                String.format("%.2f", m.totalReturn() * 100), String.format("%.2f", m.sharpe()),
                String.format("%.2f", m.maxDrawdown() * 100), m.totalTrades());
        } finally {
            BacktestGuard.end();
        }
    }

    static void runTask(String name, Container c) {
        switch (name) {
            case "data_collect" -> collect(c);
            case "auto_diag"    -> diagnose(c);
            case "batch_score"  -> batchScore(c);
            case "auto_reflect" -> reflect(c);
            case "invalidation_check" -> invalidationCheck(c);
            case "agent_heartbeat" -> c.get(com.jujin.harness.diagnosis.experience.AgentHeartbeat.class).tick(true);
            case "pre_market"   -> preMarket(c);
            case "cleanup"      -> { cleanupOldOutputs(); cleanupFactorPanels(c);
                                     purgeExpiredMemories(c); }
            case "tool_health"  -> c.get(com.jujin.harness.app.ops.ToolDegradationMonitor.class).checkAndAlert();
            case "run_backtest" -> runBacktest(c);
            default -> throw new IllegalArgumentException("Unknown task: " + name);
        }
    }
}
