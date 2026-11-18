package com.jujin.harness.scheduler;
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
 * Unified scheduler — single daemon thread, daily wall-clock tasks.
 *
 * <pre>
 * 09:00  pre_market     盘前数据刷新
 * 15:30  data_collect   收盘采集 (K线+板块+基本面)
 * 17:00  auto_diag      自动诊股
 * 20:30  batch_score    批量评分
 * 06:00  auto_reflect   记忆反思（含经验闭环 C1 矛盾复盘）
 * 06:30  invalidation_check 验证单巡检（经验闭环 C2）
 * 04:00  cleanup        输出清理 + DB 备份
 * 5min   agent_heartbeat 心跳 tick（独立线程；节拍判定在 HeartbeatClock）
 * </pre>
 *
 * <p><b>调度纪律</b>（审计 2026-09）：
 * <ul>
 *   <li><b>per-task 互斥</b> — 定时执行与手动 trigger 共用 {@link #beginTask}，
 *       同一任务绝不双跑（旧缺陷：trigger 与 15:30 采集并跑、诊断双份计费、回测污染共享缓存）；
 *       手动撞车返回 409，定时撞车记录 skipped 后跳过。</li>
 *   <li><b>fixed-delay 自排程</b> — 每天任务结束后按墙钟重算次日延迟；旧 fixed-rate 下
 *       一次 5 小时长任务会把后续每天的触发相位永久前移。</li>
 *   <li><b>catch Throwable</b> — Error 不再静默杀死周期任务。</li>
 *   <li>状态文件 temp+rename 原子写，调度线程与 trigger 线程并发不再撕裂。</li>
 * </ul>
 */
public final class SchedulerModule implements ModuleEx {

    private static final Logger LOG = LoggerFactory.getLogger(SchedulerModule.class);

    /** Shared task status — visible to status route + persisted to disk. */
    static final Map<String, String> taskStatus = new ConcurrentHashMap<>();
    private static volatile Path stateFile;
    /** 各任务上次开始执行的时间戳（启动自愈的判据；与 taskStatus 展示态分离）。 */
    private static final java.util.Map<String, Long> lastRunAt =
        new java.util.concurrent.ConcurrentHashMap<>();
    /** 自愈阈值：每日任务超过此时长未跑 = 视为错过（24h + 宽限）。 */
    private static final long CATCH_UP_STALE_MS = 26 * 3_600_000L;

    /** per-task 互斥表 — 定时与手动 trigger 共用，同任务不双跑。 */
    private static final ConcurrentHashMap<String, Boolean> RUNNING = new ConcurrentHashMap<>();
    private static final Object STATE_LOCK = new Object();

    /** 领取任务执行权；false = 同名任务已在运行。 */
    static boolean beginTask(String name) {
        return RUNNING.putIfAbsent(name, Boolean.TRUE) == null;
    }

    static void endTask(String name) {
        RUNNING.remove(name);
    }

    private static long minutesUntil(int h, int m) {
        var now = LocalTime.now(com.jujin.harness.market.TimeUtils.CN_ZONE);   // 审计 2026-11-18 P2-1：调度时间锚定 CN 时区（主机时区非 Asia/Shanghai 时任务会在错误时间触发）
        long target = h * 60L + m;
        long current = now.getHour() * 60L + now.getMinute();
        long delay = target - current;
        return delay <= 0 ? delay + 24 * 60 : delay;
    }

    @Override
    public void bind(Binder b) {

        // 手动 trigger 的注入宿主：hook 交付 Container，handler 构造注入本服务
        // （2026-11-07 审计：废除 static Container + lambda 抓取的反模式）
        b.bind(SchedulerAdmin.class).to(SchedulerAdmin.class);

        b.contribute(RuntimeHook.class).add("scheduler", new RuntimeHook() {
            private ScheduledExecutorService exec;
            private java.util.concurrent.ScheduledExecutorService heartbeatExec;

            @Override public void start(Container c) {
                c.get(SchedulerAdmin.class).attach(c);
                stateFile = com.jujin.harness.market.DataLayout.runtimeDir()
                    .resolve("scheduler.json");
                loadState();

                exec = Executors.newSingleThreadScheduledExecutor(r -> {
                    var t = new Thread(r, "jujin-scheduler");
                    t.setDaemon(true);
                    return t;
                });

                schedule(c, "data_collect",  minutesUntil(15, 30), 15, 30, () -> collect(c));
                schedule(c, "auto_diag",     minutesUntil(17, 0), 17, 0, () -> diagnose(c));
                schedule(c, "batch_score",   minutesUntil(20, 30), 20, 30, () -> batchScore(c));
                schedule(c, "auto_reflect",   minutesUntil(6, 0), 6, 0, () -> reflect(c));
                schedule(c, "invalidation_check", minutesUntil(6, 30), 6, 30, () -> invalidationCheck(c));
                schedule(c, "pre_market",    minutesUntil(9, 0), 9, 0, () -> preMarket(c));
                schedule(c, "cleanup",       minutesUntil(4, 0), 4, 0, () -> { cleanupOldOutputs(); backupDatabase(); purgeExpiredMemories(c); });

                // ── 启动自愈（2026-11-15）──────────────────────────────────
                // 应用内调度器错过窗口时 minutesUntil 会顺延到明天（不补跑）——长期停运后
                // 数据缺口只能人工发现。分工：
                //   · 日线/板块/财务：已有 DataCollector.catchUpAllMarketsIfStale 负责
                //     （按真实数据滞后判定 + force 标记防重 + 重试环，比调度历史更精确）
                //   · 维度预热（stock_info/news/fundflow）：此前无任何补跑——本自愈补上，
                //     resume 语义（doneCodes 断点续跑，不重置 phase，跳过已富化/已抓取）
                // 异步执行，不阻塞启动。
                Thread.ofVirtual().name("startup-catch-up").start(() -> {
                    try {
                        var warm = c.get(com.jujin.harness.market.collector.DataBackfillService.class);
                        if (warm.isRunning()) return;   // 已在跑（如上次启动的手动任务）
                        var accounts = c.get(com.jujin.harness.market.store.AccountStore.class);
                        var codes = new java.util.ArrayList<String>();
                        for (var acct : accounts.accounts()) codes.addAll(accounts.watchlist(acct.id()));
                        // 无自选 → 全市场（概念富化本就该覆盖全市场；news/flow 各自有
                        // fresh 守卫 + 限流，不会失控）。resume 语义跳过已完成代码。
                        var scope = codes.isEmpty() ? "<全市场>"
                            : codes.stream().limit(200).toList().toString();
                        var target = codes.isEmpty() ? null
                            : codes.stream().limit(200).toList();
                        LOG.info("[scheduler] 启动自愈：维度续跑开始（{}）", scope);
                        // 启动自愈也持维护 lease（2026-11-18-R2 A1）——维度预热写 stock_info（market.db）
                        var prog = com.jujin.harness.app.ops.MaintenanceGuard.withLease(
                            "startup-catch-up", () ->
                                warm.resume(java.util.Set.of("stock_info", "news", "fundflow"), target));
                        LOG.info("[scheduler] 启动自愈：维度续跑完成（{}，phases={})",
                            scope, prog.phases.keySet());
                        lastRunAt.put("dimension_warm", System.currentTimeMillis());
                        saveState();
                    } catch (Exception e) {
                        LOG.warn("[scheduler] 启动自愈失败（不影响调度）: {}", DataUtils.errorMessage(e));
                    }
                });

                // 心跳：5 分钟 tick —— 调度器只当闹钟，节拍判定在 HeartbeatClock（§7.2）；
                // tick 本体快（时钟判定），触发后的确定性扫描 + LLM 决策在虚拟线程异步跑
                var heartbeat = c.get(com.jujin.harness.diagnosis.experience.AgentHeartbeat.class);
                // 心跳 tick 用独立线程：单线程 exec 会被分钟级每日任务（如 15:30 全市场采集）
                // 占满，POST_MARKET 窗口（15:30-16:30）会被系统性吞掉（审计 P1-2）
                heartbeatExec = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    r -> { var t = new Thread(r, "agent-heartbeat-clock"); t.setDaemon(true); return t; });
                heartbeatExec.scheduleAtFixedRate(() -> {
                    if (!beginTask("agent_heartbeat")) {
                        taskStatus.put("agent_heartbeat", "skipped-overlap");
                        return;
                    }
                    try {
                        taskStatus.put("agent_heartbeat", heartbeat.tick());
                    } catch (Throwable t) {
                        LOG.error("[scheduler] agent_heartbeat tick failed: {}", DataUtils.errorMessage(t));
                        taskStatus.put("agent_heartbeat", "error: " + DataUtils.errorMessage(t));
                    } finally {
                        endTask("agent_heartbeat");
                        saveState();
                    }
                }, 5, 5, TimeUnit.MINUTES);

                LOG.info("Scheduler started: 7 daily tasks + heartbeat clock");
                taskStatus.put("_status", "running");
                taskStatus.put("_since", Instant.now().toString());
                saveState();
            }

            @Override public void stop(Container c) {
                if (exec != null) exec.shutdownNow();
                // 轮次 3 修复 M2：心跳时钟此前不随 stop 关闭——stop-再启动场景
                // 双心跳实例互抢 agent_heartbeat 互斥与状态文件
                if (heartbeatExec != null) heartbeatExec.shutdownNow();
                taskStatus.put("_status", "stopped");
            }

            /** 每日 fixed-delay 自排程：完成（含失败）后按墙钟重算下一次延迟。 */
            private void schedule(Container c, String name, long delayMinutes,
                                  int hour, int minute, Runnable task) {
                taskStatus.put(name, "scheduled in " + delayMinutes + " min");
                saveState();
                Runnable cycle = new Runnable() {
                    @Override public void run() {
                        if (!beginTask(name)) {
                            taskStatus.put(name, "skipped-overlap @"
                                + LocalTime.now(com.jujin.harness.market.TimeUtils.CN_ZONE).truncatedTo(java.time.temporal.ChronoUnit.MINUTES));
                            saveState();
                        } else {
                            try {
                                lastRunAt.put(name, System.currentTimeMillis());
                                // 维护窗口（DataPack 导入）内任务跳过而非报错（2026-11-18-R2 A1）——
                                // 定时任务撞上换库窗口是正常事件，状态可见即可，次日自排程照常
                                try {
                                    com.jujin.harness.app.ops.MaintenanceGuard.withLease(name, () -> {
                                        task.run();
                                        return null;
                                    });
                                    taskStatus.put(name, "ok @"
                                        + LocalTime.now(com.jujin.harness.market.TimeUtils.CN_ZONE).truncatedTo(java.time.temporal.ChronoUnit.MINUTES));
                                } catch (com.jujin.harness.app.ops.MaintenanceGuard.MaintenanceRejectedException e) {
                                    LOG.info("[scheduler] {} skipped — maintenance window", name);
                                    taskStatus.put(name, "skipped-maintenance");
                                }
                            } catch (Throwable t) {
                                LOG.error("[scheduler] {} failed: {}", name, DataUtils.errorMessage(t), t);
                                taskStatus.put(name, "error: " + DataUtils.errorMessage(t));
                            } finally {
                                endTask(name);
                                saveState();
                            }
                        }
                        exec.schedule(this, minutesUntil(hour, minute), TimeUnit.MINUTES);
                    }
                };
                exec.schedule(cycle, delayMinutes, TimeUnit.MINUTES);
            }
        });

        // Status route
        b.contribute(Route.class).add(
            Route.get("/api/scheduler/status", ctx -> {
                var m = new LinkedHashMap<>(taskStatus);
                ctx.sendJson(200, m);
            })
        );
        // Manual trigger route — handler 类 + 构造注入（freeway 规则 9）
        b.contribute(Route.class).add(
            Route.post("/api/scheduler/trigger/{name}", TriggerHandler.class)
        );
    }

    /** 手动触发路由 — 注入 {@link SchedulerAdmin}，与定时任务共用互斥与状态语义。 */
    public static final class TriggerHandler implements com.jujin.freeway.http.route.RouteHandler {
        private final SchedulerAdmin admin;

        public TriggerHandler(@com.jujin.freeway.ioc.annotation.Inject SchedulerAdmin admin) {
            this.admin = admin;
        }

        @Override public void handle(com.jujin.freeway.http.HttpExchange ctx) throws Exception {
            var name = ctx.pathVar("name").orElse("");
            if (name.isBlank()) {
                ctx.sendJson(400, Map.of("error", "missing task name"));
                return;
            }
            LOG.info("Manual trigger requested: {} (container={})", name, admin.ready());
            if (!admin.ready()) {
                taskStatus.put(name, "error: container not ready");
                ctx.sendJson(503, Map.of("error", "container not ready"));
                return;
            }
            // 维护窗口（DataPack 导入）内手动 trigger 直接 503（2026-11-18-R2 A1）
            if (com.jujin.harness.app.ops.MaintenanceGuard.active()) {
                ctx.sendJson(503, Map.of("error",
                    "系统维护中（" + com.jujin.harness.app.ops.MaintenanceGuard.reason() + "）",
                    "retryAfter", "30s"));
                return;
            }
            // 与定时执行同一把互斥锁：撞车立即 409，而不是静默双跑（旧缺陷）
            if (!beginTask(name)) {
                ctx.sendJson(409, Map.of("error", "task is running: " + name));
                return;
            }
            ctx.sendJson(202, Map.of("triggered", name));
            Thread.ofVirtual().name("trigger-" + name).start(() -> {
                try {
                    // 手动 trigger 全程持维护 lease——排空必须看到分钟级任务在途
                    com.jujin.harness.app.ops.MaintenanceGuard.withLease(name, () -> {
                        admin.runTask(name);
                        return null;
                    });
                    taskStatus.put(name, "manual-ok @" + LocalTime.now(com.jujin.harness.market.TimeUtils.CN_ZONE).truncatedTo(java.time.temporal.ChronoUnit.MINUTES));
                } catch (com.jujin.harness.app.ops.MaintenanceGuard.MaintenanceRejectedException e) {
                    taskStatus.put(name, "skipped-maintenance");
                    LOG.info("Manual trigger {} skipped — maintenance window", name);
                } catch (Throwable t) {
                    taskStatus.put(name, "manual-error: " + DataUtils.errorMessage(t));
                    LOG.warn("Manual trigger {} failed: {}", name, DataUtils.errorMessage(t));
                } finally {
                    endTask(name);
                    saveState();
                }
            });
        }
    }

    // ── task bodies ──────────────────────────────────────────

    /** 维度预热上限（新闻源限流下自选并集通常远小于此）。 */
    private static final int DIMENSION_WARM_MAX = 200;

    static void collect(Container c) {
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
            try {
                var es = c.get(com.jujin.harness.market.collector.CorporateEventSyncService.class);
                int done = 0;
                for (String code : evCodes) done += es.syncFromHithink(code);
                LOG.info("Event factor sync: {} watchlist codes processed", evCodes.size());
            } catch (Exception e) {
                LOG.warn("Event factor sync failed: {}", e.getMessage());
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
                try {
                    var bf = c.get(com.jujin.harness.market.collector.DataBackfillService.class);
                    var prog = bf.backfill(java.util.Set.of("news", "fundflow"), warmList);
                    LOG.info("Dimension warm done: phases={} codes={}", prog.phases.keySet(), warmList.size());
                } catch (Exception e) {
                    LOG.warn("Dimension warm failed: {}", e.getMessage());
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
            taskStatus.put("batch_score", "skipped: calibration running");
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
            var cons = c.get(com.jujin.harness.chat.SessionConsolidator.class);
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
    }

    /**
     * 行情库每日一致性快照 — {@code VACUUM INTO}（SQLite 官方 API），留最近 7 份。
     * 先 VACUUM 到临时名、成功才原子改名：半成品永不冒充当日备份。
     */
    static void backupDatabase() {
        var dbFile = com.jujin.harness.market.DataLayout.marketDb();
        var backupDir = com.jujin.harness.market.DataLayout.backupsDir();
        var ts = java.time.LocalDate.now(com.jujin.harness.market.TimeUtils.CN_ZONE).toString();
        var backup = backupDir.resolve("market-" + ts + ".db");
        try {
            if (!Files.exists(dbFile)) {
                LOG.warn("SQLite backup skipped: 行情库不存在 {}", dbFile);
                return;
            }
            Files.createDirectories(backupDir);
            if (Files.exists(backup)) return;   // 当日已备份
            var tmp = backupDir.resolve(".market-" + ts + ".db.vacuuming");
            Files.deleteIfExists(tmp);
            try (var conn = java.sql.DriverManager.getConnection("jdbc:sqlite:" + dbFile);
                 var ps = conn.prepareStatement("VACUUM INTO ?")) {
                ps.setString(1, tmp.toString());
                ps.execute();
            }
            try {
                Files.move(tmp, backup, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, backup, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            LOG.info("SQLite backup: {} ({}MB)", backup.getFileName(),
                Files.size(backup) / 1024 / 1024);
            // 保留最近 7 份（含旧命名 fundamentals-*，让存量自然轮转掉）
            try (var files = Files.list(backupDir)) {
                var sorted = files
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith("market-") || n.startsWith("fundamentals-");
                    })
                    .sorted(java.util.Comparator.reverseOrder()).toList();
                for (int i = 7; i < sorted.size(); i++) {
                    try { Files.delete(sorted.get(i)); } catch (IOException ignored) {}
                }
            }
        } catch (Exception e) { LOG.warn("SQLite backup failed: {}", e.getMessage()); }
    }

    /** 清理过期记忆（TTL 到期的 stock/pattern/digest 条目）。 */
    static void purgeExpiredMemories(Container c) {
        try {
            int n = c.get(com.jujin.harness.infra.memory.MemoryStore.class).purgeExpired();
            if (n > 0) LOG.info("Expired memory purge: {} rows removed", n);
        } catch (Exception e) { LOG.warn("Memory purge failed: {}", e.getMessage()); }
    }

    static void cleanupOldOutputs() {
        var base = com.jujin.harness.market.DataLayout.outputsDir();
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
        var tradingStrategy = descriptor.createStrategy();
        var config = new BacktestConfig(
            java.time.LocalDate.of(2025, 1, 1),
            java.time.LocalDate.of(2026, 7, 24),
            1_000_000, descriptor.benchmarkCode(), 0);
        // 定时任务保持原行为: 顺序评分路径(无批量管道)
        var provider = new ScoringSignalProvider(tradingStrategy, stockInfoIndex,
            factorEngine, klineStore, finDataStore, sectorHeatService);
        var portfolio = new BacktestPortfolio(config.initialCapital(),
            descriptor.singleMaxPct() / 100.0,
            descriptor.cashBufferPct() / 100.0,
            false, null,
            descriptor.pyramid());
        try {
            var result = engine.runPipelined(config, provider, marketData, portfolio, null);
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
            case "cleanup"      -> { cleanupOldOutputs(); backupDatabase(); }
            case "run_backtest" -> runBacktest(c);
            default -> throw new IllegalArgumentException("Unknown task: " + name);
        }
    }

    /** 时长标签（自愈日志用）。 */
    private static String ageLabel(long ms) {
        long h = ms / 3_600_000L;
        return h >= 24 ? (h / 24) + " 天" : h + " 小时";
    }

    static void saveState() {
        var file = stateFile;
        if (file == null) return;
        synchronized (STATE_LOCK) {
            try {
                var root = new LinkedHashMap<String, Object>();
                root.put("status", new LinkedHashMap<>(taskStatus));
                root.put("lastRunAt", new LinkedHashMap<>(lastRunAt));
                com.jujin.harness.market.AtomicWrite.write(file, JsonUtils.toJson(root));
            } catch (Exception e) {
                // 轮次 3 修复 M3：写失败静默 = lastRunAt 持久化退化且无痕，重启自愈判据失效
                LOG.warn("[scheduler] saveState failed ({}): {}", file, e.getMessage());
            }
        }
    }

    static void loadState() {
        try {
            if (Files.exists(stateFile)) {
                var obj = JsonUtils.parseObject(Files.readString(stateFile));
                if (obj == null) return;
                // 新格式：{status:{...}, lastRunAt:{...}}；兼容旧格式（平铺 status 串）
                var statusObj = obj.getObject("status");
                if (statusObj != null) {
                    for (String k : statusObj.keySet()) taskStatus.put(k, statusObj.getString(k));
                } else {
                    for (String k : obj.keySet()) taskStatus.put(k, obj.getString(k));
                }
                var lra = obj.getObject("lastRunAt");
                if (lra != null) {
                    for (String k : lra.keySet()) {
                        Long v = lra.getLong(k);
                        if (v != null) lastRunAt.put(k, v);
                    }
                }
            }
        } catch (Exception e) {
            // 轮次 3 修复 M3：状态文件损坏 = 静默 fresh start，需留痕
            LOG.warn("[scheduler] loadState failed — starting fresh: {}", e.getMessage());
        }
    }
}
