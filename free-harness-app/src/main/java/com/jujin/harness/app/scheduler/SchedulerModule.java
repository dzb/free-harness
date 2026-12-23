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
 * 04:00  cleanup        输出清理 + 记忆过期清理
 * 5min   agent_heartbeat 心跳 tick（独立线程；节拍判定在 HeartbeatClock）
 * </pre>
 *
 * <p><b>调度纪律</b>：
 * <ul>
 *   <li><b>per-task 互斥</b> — 定时执行与手动 trigger 共用 {@code SchedulerState.beginTask}，
 *       同一任务绝不双跑（旧缺陷：trigger 与 15:30 采集并跑、诊断双份计费、回测污染共享缓存）；
 *       手动撞车返回 409，定时撞车记录 skipped 后跳过。</li>
 *   <li><b>30s 墙钟 tick</b>（2026-11-23）— 旧的 {@code schedule(delay)} 依赖
 *       {@code nanoTime}（CLOCK_MONOTONIC），系统休眠期间不走，醒来后当天任务整体迟到数小时。
 *       现在由 tick 每 30 秒用 CN 墙钟判断「今天已过点且今天没跑过」并补跑，判定见
 *       {@link SchedulerPlan#shouldRunNow}。</li>
 *   <li><b>tick 与执行分离</b> — tick 只判断/提交；任务跑在独立单线程执行器上，
 *       20 分钟的全市场采集不会堵住 tick，也不会导致后续任务判断失效；单线程保证
 *       补跑按时刻顺序串行（15:30 采集跑完后，20:30 的评分紧接着执行而不是被丢弃）。</li>
 *   <li><b>catch Throwable</b> — Error 不再静默杀死周期任务。</li>
 *   <li>状态文件 temp+rename 原子写，调度线程与 trigger 线程并发不再撕裂。</li>
 * </ul>
 */
public final class SchedulerModule implements ModuleEx {

    private static final Logger LOG = LoggerFactory.getLogger(SchedulerModule.class);

    @Override
    public void bind(Binder b) {

        // 调度状态单一所有者（审计 2026-11-19 F3）——taskStatus/lastRunAt/互斥表
        // 从本类的静态可变表收编进 IoC singleton：随容器创建/关闭，多容器不互染。
        b.bind(SchedulerState.class).to(SchedulerState.class);

        // 手动 trigger 的注入宿主：hook 交付 Container，handler 构造注入本服务
        // （2026-11-07 审计：废除 static Container + lambda 抓取的反模式）
        b.bind(SchedulerAdmin.class).to(SchedulerAdmin.class);

        b.contribute(RuntimeHook.class).add("scheduler", new RuntimeHook() {
            /** 30s tick：只做墙钟判断 + 提交，绝不执行任务本体。 */
            private ScheduledExecutorService exec;
            /** 任务执行器：单线程顺序跑（补跑按时刻顺序串行，长任务不堵 tick）。 */
            private java.util.concurrent.ExecutorService workExec;
            /** 自定义研究任务执行器：独立单线程，不与固定维护任务抢队列。 */
            private java.util.concurrent.ExecutorService researchExec;
            private java.util.concurrent.ScheduledExecutorService heartbeatExec;
            /** 首启让路日志只打一次（每 30s tick 不刷屏）。 */
            private volatile boolean firstRunPendingLogged;

            @Override public void start(Container c) {
                c.get(SchedulerAdmin.class).attach(c);
                SchedulerState state = c.get(SchedulerState.class);
                state.attach(com.jujin.harness.kernel.DataLayout.runtimeDir()
                    .resolve("scheduler.json"));

                exec = Executors.newSingleThreadScheduledExecutor(r -> {
                    var t = new Thread(r, "jujin-scheduler");
                    t.setDaemon(true);
                    return t;
                });
                workExec = Executors.newSingleThreadExecutor(r -> {
                    var t = new Thread(r, "jujin-scheduler-worker");
                    t.setDaemon(true);
                    return t;
                });
                researchExec = Executors.newSingleThreadExecutor(r -> {
                    var t = new Thread(r, "jujin-research-scheduler");
                    t.setDaemon(true);
                    return t;
                });
                // 上次进程若在研究中崩溃，状态会停在 running → 标记 interrupted（不自动补跑，
                // 避免重启即重复推送；当天已过点由用户下次手动触发/次日再跑）
                try {
                    c.get(ResearchScheduleStore.class).resetStaleRunning();
                } catch (Exception e) {
                    LOG.warn("[scheduler] 自定义任务状态复位失败: {}", DataUtils.errorMessage(e));
                }

                // 墙钟 tick（2026-11-23）：initialDelay=0 → 启动后立刻判断一次，
                // 「应用在目标时刻之后启动 / 机器休眠醒得晚」都会在 ≤30s 内补跑当天任务。
                // 判定基于 CN 墙钟日期与 lastRunAt，不再依赖 nanoTime 的相对延迟。
                exec.scheduleWithFixedDelay(() -> tick(state, c), 0, 30, TimeUnit.SECONDS);

                // ── 启动自愈（2026-11-15）──────────────────────────────────
                // 每日任务本身已由 30s 墙钟 tick 补跑（2026-11-23）；本块只负责
                // **维度预热**（stock_info/news/fundflow）的断点续跑 — 它不走每日计划表。
                // 分工：
                //   · 日线/板块/财务：已有 DataCollector.catchUpAllMarketsIfStale 负责
                //     （按真实数据滞后判定 + force 标记防重 + 重试环，比调度历史更精确）
                //   · 维度预热（stock_info/news/fundflow）：此前无任何补跑——本自愈补上，
                //     resume 语义（doneCodes 断点续跑，不重置 phase，跳过已富化/已抓取）
                // 异步执行，不阻塞启动。
                Thread.ofVirtual().name("startup-catch-up").start(() -> {
                    if (Boolean.getBoolean("freeway.data.catchup.skip")) {
                        LOG.info("[scheduler] 启动自愈跳过（freeway.data.catchup.skip=true）");
                        return;
                    }
                    // 首启未完成时让路：resume 会占住单飞的 DataBackfillService，
                    // 与 /setup 的快速模式抢锁（2026-11-19 首启实测 409）。
                    if (com.jujin.harness.market.collector.FirstRunGate.pending()) {
                        LOG.info("[scheduler] 启动自愈让路 — 首启未完成（ready 后由后台补数接管）");
                        return;
                    }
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
                        // 启动自愈只补新鲜度，不参与深度窗口：三个阶段（stock_info/news/fundflow）
                        // 是「已有的补齐/更新」职责，套 collect.historyYears 会在升级后把全市场
                        // 重拉一遍（5579 只），纯属浪费。深度由首启快速模式 / 后台全量 / 显式深补负责。
                        var prog = com.jujin.harness.app.ops.MaintenanceGuard.withLease(
                            "startup-catch-up", () ->
                                warm.resume(java.util.Set.of("stock_info", "news", "fundflow"),
                                    target));
                        LOG.info("[scheduler] 启动自愈：维度续跑完成（{}，phases={})",
                            scope, prog.phases.keySet());
                        state.markRun("dimension_warm", System.currentTimeMillis());
                        state.saveState();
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
                    if (!state.beginTask("agent_heartbeat")) {
                        state.putStatus("agent_heartbeat", "skipped-overlap");
                        return;
                    }
                    try {
                        state.putStatus("agent_heartbeat", heartbeat.tick());
                    } catch (Throwable t) {
                        LOG.error("[scheduler] agent_heartbeat tick failed: {}", DataUtils.errorMessage(t));
                        state.putStatus("agent_heartbeat", "error: " + DataUtils.errorMessage(t));
                    } finally {
                        state.endTask("agent_heartbeat");
                        state.saveState();
                    }
                }, 5, 5, TimeUnit.MINUTES);

                LOG.info("Scheduler started: 7 daily wall-clock tasks (30s tick) + heartbeat clock");
                state.putStatus("_status", "running");
                state.putStatus("_since", Instant.now().toString());
                state.saveState();
            }

            @Override public void stop(Container c) {
                if (exec != null) exec.shutdownNow();
                // 任务执行器随容器关闭：中断在跑的每日任务（与旧单线程语义一致），
                // 且不再接受新排队
                if (workExec != null) workExec.shutdownNow();
                if (researchExec != null) researchExec.shutdownNow();
                // 轮次 3 修复 M2：心跳时钟此前不随 stop 关闭——stop-再启动场景
                // 双心跳实例互抢 agent_heartbeat 互斥与状态文件
                if (heartbeatExec != null) heartbeatExec.shutdownNow();
                c.get(SchedulerState.class).close();
                c.get(SchedulerState.class).putStatus("_status", "stopped");
            }

            /**
             * 30 秒一次的墙钟 tick：判断哪些每日任务"今天已过点且今天还没跑"，
             * 领取互斥后提交给执行器。**不在本线程跑任务本体** —— 否则 20 分钟的
             * 全市场采集会堵住 tick，后续任务既不能按时提交，补跑判断也停摆。
             */
            private void tick(SchedulerState state, Container c) {
                try {
                    // 测试/应急开关（生产不设）：整容器 smoke 测试不该在 CI 里真跑
                    // 全市场采集/自动调股。沿用仓库既有 freeway.data.*.skip 家族命名。
                    if (Boolean.getBoolean("freeway.scheduler.daily.skip")) return;

                    // 首启未完成时让路：启动即补跑会与 /setup 快速模式抢
                    // DataBackfillService 单飞锁（2026-11-19 实测 409）。ready 后
                    // 下一个 tick（≤30s）自然接手，任务不会丢。
                    if (com.jujin.harness.market.collector.FirstRunGate.pending()) {
                        if (!firstRunPendingLogged) {
                            LOG.info("[scheduler] 首个 tick 让路 — 首启未完成，ready 后自动补跑当日任务");
                            firstRunPendingLogged = true;
                        }
                        return;
                    }
                    firstRunPendingLogged = false;

                    var now = SchedulerPlan.nowCn();
                    // 按时刻顺序提交：启动/唤醒时错过多条也串行执行，不并发轰炸
                    for (String name : SchedulerPlan.dueTasks(now, state::lastRunAt)) {
                        if (!state.beginTask(name)) {
                            // 理论上只在"手动 trigger 正在跑"时出现（其时已 markRun），
                            // 留痕即可，下一个 tick 会按 lastRunAt 自行收敛
                            state.putStatus(name, "skipped-overlap @" + SchedulerPlan.hhmm(now.toLocalTime()));
                            continue;
                        }
                        // 标记"今天跑过"在**提交时**：排队/执行期间 lastRunAt 已生效，
                        // 重启判重、手动 trigger 后当天不补跑都以此为准
                        state.markRun(name, System.currentTimeMillis());
                        state.putStatus(name, "queued @" + SchedulerPlan.hhmm(now.toLocalTime()));
                        state.saveState();
                        try {
                            workExec.execute(() -> runScheduled(state, c, name));
                        } catch (java.util.concurrent.RejectedExecutionException e) {
                            // 容器正在关闭：释放互斥，避免状态文件留下虚假"在途"
                            state.endTask(name);
                            state.putStatus(name, "error: scheduler shutting down");
                            state.saveState();
                        }
                    }
                    submitResearchTasks(c);
                } catch (Throwable t) {
                    LOG.error("[scheduler] tick failed: {}", DataUtils.errorMessage(t), t);
                }
            }

            /**
             * 自定义研究任务：与固定任务同一次 tick 判定，但走独立执行器。
             * 只有到点且今天没跑过的任务会被提交；提交前先落 lastRunAt（防重启重跑）。
             */
            private void submitResearchTasks(Container c) {
                try {
                    var runner = c.get(ResearchScheduleRunner.class);
                    var store = c.get(ResearchScheduleStore.class);
                    for (var task : runner.dueTasks(
                            com.jujin.harness.market.TimeUtils.nowCnDateTime())) {
                        String id = String.valueOf(task.get("id"));
                        if (!runner.begin(id)) continue;   // 正在手动试跑或上一轮未结束
                        try {
                            store.markRunning(id);
                        } catch (RuntimeException e) {
                            runner.end(id);
                            continue;
                        }
                        try {
                            researchExec.execute(() -> {
                                try {
                                    var outcome = runner.run(task);
                                    store.markFinished(id,
                                        String.valueOf(outcome.get("status")),
                                        (String) outcome.get("error"),
                                        (String) outcome.get("reportId"),
                                        (String) outcome.get("reportUrl"),
                                        ((Number) outcome.get("elapsedMs")).longValue());
                                } catch (Throwable t) {
                                    store.markFinished(id, "failed",
                                        DataUtils.errorMessage(t), null, null, 0);
                                    LOG.error("[scheduler] research task {} failed: {}",
                                        id, DataUtils.errorMessage(t));
                                } finally {
                                    runner.end(id);
                                }
                            });
                        } catch (java.util.concurrent.RejectedExecutionException e) {
                            runner.end(id);
                            store.markFinished(id, "failed", "scheduler shutting down",
                                null, null, 0);
                        }
                    }
                } catch (Throwable t) {
                    LOG.warn("[scheduler] research tasks tick failed: {}",
                        DataUtils.errorMessage(t));
                }
            }

            /** 执行器上的任务包装：互斥/租约/状态文案与旧调度周期一致。 */
            private void runScheduled(SchedulerState state, Container c, String name) {
                try {
                    // 维护窗口（DataPack 导入）内任务跳过而非报错（2026-11-18-R2 A1）
                    try {
                        com.jujin.harness.app.ops.MaintenanceGuard.withLease(name, () -> {
                            SchedulerTasks.runTask(name, c);
                            return null;
                        });
                        state.putStatus(name, "ok @" + SchedulerPlan.hhmm(SchedulerPlan.nowCn().toLocalTime()));
                    } catch (com.jujin.harness.app.ops.MaintenanceGuard.MaintenanceRejectedException e) {
                        LOG.info("[scheduler] {} skipped — maintenance window", name);
                        state.putStatus(name, "skipped-maintenance");
                    }
                } catch (Throwable t) {
                    LOG.error("[scheduler] {} failed: {}", name, DataUtils.errorMessage(t), t);
                    state.putStatus(name, "error: " + DataUtils.errorMessage(t));
                } finally {
                    state.endTask(name);
                    state.saveState();
                }
            }
        });

        // 调度状态快照并入 ops-status 的 get_system_status（组合而非独立工具）
        b.bind(SchedulerStatusAbility.class).to(SchedulerStatusAbility.class);
        b.bind(com.jujin.harness.app.ops.ToolDegradationMonitor.class)
            .to(com.jujin.harness.app.ops.ToolDegradationMonitor.class);

        // Status route — handler 类（构造注入 SchedulerState；lambda 读不到容器）
        b.contribute(Route.class).add(
            Route.get("/api/scheduler/status", StatusHandler.class)
        );
        // Manual trigger route — handler 类 + 构造注入（freeway 规则 9）
        b.contribute(Route.class).add(
            Route.post("/api/scheduler/trigger/{name}", TriggerHandler.class)
        );

        // 自定义研究任务（叠加层）——只读白名单 + 存储/CRUD。
        // 执行器尚未接入：任务保存后不会自动触发（GET 返回 executor=not_wired）。
        b.bind(ResearchScheduleStore.class).to(ResearchScheduleStore.class);
        b.bind(ResearchScheduleRunner.class).to(ResearchScheduleRunner.class);
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(ResearchScheduleAbility.class);
        var routes = b.contribute(Route.class);
        routes.add(Route.get("/api/scheduler/research-tasks",
            ResearchScheduleHandlers.ListTasks.class));
        routes.add(Route.post("/api/scheduler/research-tasks",
            ResearchScheduleHandlers.CreateTask.class));
        routes.add(Route.patch("/api/scheduler/research-tasks/{id}",
            ResearchScheduleHandlers.UpdateTask.class));
        routes.add(Route.delete("/api/scheduler/research-tasks/{id}",
            ResearchScheduleHandlers.DeleteTask.class));
    }

    /**
     * GET /api/scheduler/status — 调度状态快照（SchedulerState 单源）。
     *
     * <p>文案由 {@link SchedulerState#readableSnapshot} 现场生成（"ok @15:31 · next 15:30
     * (明天 · 今天已跑)"），不再是启动时算一次就永不更新的 "scheduled in 139 min"。
     */
    public static final class StatusHandler implements com.jujin.freeway.http.route.RouteHandler {
        private final SchedulerState state;
        public StatusHandler(@com.jujin.freeway.ioc.annotation.Inject SchedulerState state) {
            this.state = state;
        }
        @Override public void handle(com.jujin.freeway.http.HttpExchange ctx) throws Exception {
            ctx.sendJson(200, state.readableSnapshot(SchedulerPlan.nowCn()));
        }
    }

    /** 手动触发路由 — 注入 {@link SchedulerAdmin}，与定时任务共用互斥与状态语义。 */
    public static final class TriggerHandler implements com.jujin.freeway.http.route.RouteHandler {
        private final SchedulerAdmin admin;
        private final SchedulerState state;
        private final com.jujin.harness.app.ops.AdminAuth auth;

        public TriggerHandler(@com.jujin.freeway.ioc.annotation.Inject SchedulerAdmin admin,
                              @com.jujin.freeway.ioc.annotation.Inject SchedulerState state,
                              @com.jujin.freeway.ioc.annotation.Inject
                              com.jujin.harness.app.ops.AdminAuth auth) {
            this.admin = admin;
            this.state = state;
            this.auth = auth;
        }

        @Override public void handle(com.jujin.freeway.http.HttpExchange ctx) throws Exception {

            var name = ctx.pathVar("name").orElse("");
            if (name.isBlank()) {
                ctx.sendJson(400, Map.of("error", "missing task name"));
                return;
            }
            // 未知任务名直接拒绝：以前会 202 再把 "manual-error: Unknown task" 写成任务状态，
            // 重启后被状态接口/agent 工具当成真任务返回（实测 nonexistent 污染）。
            if (!SchedulerState.isKnownTask(name)) {
                ctx.sendJson(400, Map.of("error", "未知任务: " + name,
                    "known", new java.util.ArrayList<>(SchedulerState.KNOWN_TASKS)));
                return;
            }
            LOG.info("Manual trigger requested: {} (container={})", name, admin.ready());
            if (!admin.ready()) {
                state.putStatus(name, "error: container not ready");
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
            if (!state.beginTask(name)) {
                ctx.sendJson(409, Map.of("error", "task is running: " + name));
                return;
            }
            // 手动触发同样计入 lastRunAt（2026-11-23 wall-clock tick 的判重依据）——
            // 否则 10:00 手动跑完 15:30 的采集，tick 到点还会再跑一遍。
            state.markRun(name, System.currentTimeMillis());
            state.saveState();
            ctx.sendJson(202, Map.of("triggered", name));
            Thread.ofVirtual().name("trigger-" + name).start(() -> {
                try {
                    // 手动 trigger 全程持维护 lease——排空必须看到分钟级任务在途
                    com.jujin.harness.app.ops.MaintenanceGuard.withLease(name, () -> {
                        admin.runTask(name);
                        return null;
                    });
                    state.putStatus(name, "manual-ok @" + LocalTime.now(com.jujin.harness.market.TimeUtils.CN_ZONE).truncatedTo(java.time.temporal.ChronoUnit.MINUTES));
                } catch (com.jujin.harness.app.ops.MaintenanceGuard.MaintenanceRejectedException e) {
                    state.putStatus(name, "skipped-maintenance");
                    LOG.info("Manual trigger {} skipped — maintenance window", name);
                } catch (Throwable t) {
                    state.putStatus(name, "manual-error: " + DataUtils.errorMessage(t));
                    LOG.warn("Manual trigger {} failed: {}", name, DataUtils.errorMessage(t));
                } finally {
                    state.endTask(name);
                    state.saveState();
                }
            });
        }
    }
}
