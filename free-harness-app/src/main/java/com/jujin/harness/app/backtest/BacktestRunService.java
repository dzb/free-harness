package com.jujin.harness.app.backtest;
import com.jujin.harness.market.store.BacktestRunRepository;
import com.jujin.harness.backtest.report.BacktestResultWriter;

import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.engine.BacktestEngine;
import com.jujin.harness.backtest.guard.BacktestGuard;
import com.jujin.harness.backtest.engine.BacktestResult;
import com.jujin.harness.backtest.plugin.StrategyPlugin;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.strategy.plugin.StrategyProvider;
import com.jujin.harness.backtest.plugin.StrategyPluginRegistry;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.harness.strategy.adapter.KLineMarketDataAccess;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 回测 Job 服务 — 把"分钟级长任务"从同步 HTTP 里解放出来（Harness 的实验执行器）。
 *
 * <p>形态：submit（202+jobId，虚拟线程执行）→ status → 结果落盘不变。
 * 执行权仍走 {@link BacktestGuard} single-flight（引擎经手多份进程级共享状态，
 * 审计 F-5：并发双跑互相污染缓存/日志——个人平台串行即可）。
 *
 * <p>同步端点 {@code POST /api/backtest/run} 保留（前端兼容），内部改调
 * {@link #execute}——同一份执行构造，两条入口。
 */
public final class BacktestRunService {

    private static final Logger LOG = LoggerFactory.getLogger(BacktestRunService.class);

    /** Job 快照 — result 在 completed/stopped 时非空（BacktestResult.toJson 全量）。 */
    public record Job(String id, String strategyId, String start, String end, double capital,
                      String status, String submittedAt, String finishedAt,
                      Map<String, Object> result, String error, String strategySpecId) {
        /** 兼容旧 10 参构造（无 strategySpecId）。 */
        public Job(String id, String strategyId, String start, String end, double capital,
                   String status, String submittedAt, String finishedAt,
                   Map<String, Object> result, String error) {
            this(id, strategyId, start, end, capital, status, submittedAt, finishedAt, result,
                error, null);
        }
        /** 只有 completed 且 outcome 未截断的结果才能进入排名/对照。 */
        public boolean rankingEligible() {
            if (!"completed".equals(status)) return false;
            if (result != null && result.get("outcome") instanceof Map<?, ?> o
                    && Boolean.FALSE.equals(o.get("completed"))) {
                return false;
            }
            return true;
        }

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("id", id);
            m.put("rankingEligible", rankingEligible());
            m.put("strategyId", strategyId);
            if (strategySpecId != null) m.put("strategySpecId", strategySpecId);
            m.put("start", start);
            m.put("end", end);
            m.put("capital", capital);
            m.put("status", status);
            m.put("submittedAt", submittedAt);
            if (finishedAt != null) m.put("finishedAt", finishedAt);
            if (result != null) m.put("result", result);
            if (error != null) m.put("error", error);
            return m;
        }
    }

    private final BacktestEngine engine;
    private final KLineMarketDataAccess marketData;
    private final BacktestResultWriter serializer;
    private final com.jujin.freeway.ioc.event.EventBus eventBus;
    private final StrategyPluginRegistry registry;
    private final com.jujin.harness.market.store.BacktestRunRepository runStore;
    private final com.jujin.harness.market.service.UniverseSnapshotService universe;
    private final com.jujin.harness.market.store.FundamentalsStore fundamentals;
    private final ConcurrentHashMap<String, Job> jobs = new ConcurrentHashMap<>();
    private final int keepJobs;
    private final com.jujin.harness.kernel.BackgroundTaskQuota quota;
    private final com.jujin.harness.factor.score.CustomScoringProfileStore profileStore;
    private final com.jujin.harness.factor.dsl.FactorDslRegistry dslRegistry;
    private final com.jujin.harness.factor.score.CustomFactorScorer customScorer;
    private final com.jujin.harness.factor.panel.CustomFactorPanelStore customPanelStore;
    private final com.jujin.harness.strategy.spec.StrategyRegistry strategyRegistry;
    /** 已校验的画像快照（按 job id 固定，submit 后 PUT 改画像不影响在途 job）。 */
    private final ConcurrentHashMap<String, PinnedProfile> jobProfiles = new ConcurrentHashMap<>();

    /** 画像解析结果：不可变 profile 快照 + pin + 参数快照。 */
    public record PinnedProfile(com.jujin.harness.factor.score.CustomScoringProfile profile,
                                com.jujin.harness.factor.score.CustomProfilePin pin,
                                Map<String, Map<String, Object>> params) {}

    /** 兼容旧测试的 9 参构造（无画像依赖）。 */
    public BacktestRunService(BacktestEngine engine, KLineMarketDataAccess marketData,
                              BacktestResultWriter serializer,
                              EventBus eventBus,
                              StrategyPluginRegistry registry,
                              com.jujin.harness.market.store.BacktestRunRepository runStore,
                              com.jujin.harness.market.service.UniverseSnapshotService universe,
                              com.jujin.harness.market.store.FundamentalsStore fundamentals,
                              int keepJobs) {
        this(engine, marketData, serializer, eventBus, registry, runStore, universe,
            fundamentals, keepJobs, null, null, null, null, null);
    }

    /** 兼容旧测试的 13 参构造（无 StrategyRegistry）。 */
    public BacktestRunService(BacktestEngine engine, KLineMarketDataAccess marketData,
                              BacktestResultWriter serializer,
                              EventBus eventBus,
                              StrategyPluginRegistry registry,
                              com.jujin.harness.market.store.BacktestRunRepository runStore,
                              com.jujin.harness.market.service.UniverseSnapshotService universe,
                              com.jujin.harness.market.store.FundamentalsStore fundamentals,
                              int keepJobs,
                              com.jujin.harness.factor.score.CustomScoringProfileStore profileStore,
                              com.jujin.harness.factor.dsl.FactorDslRegistry dslRegistry,
                              com.jujin.harness.factor.score.CustomFactorScorer customScorer,
                              com.jujin.harness.factor.panel.CustomFactorPanelStore customPanelStore) {
        this(engine, marketData, serializer, eventBus, registry, runStore, universe,
            fundamentals, keepJobs, profileStore, dslRegistry, customScorer, customPanelStore,
            null);
    }

    @Inject
    public BacktestRunService(BacktestEngine engine, KLineMarketDataAccess marketData,
                              BacktestResultWriter serializer,
                              EventBus eventBus,
                              StrategyPluginRegistry registry,
                              com.jujin.harness.market.store.BacktestRunRepository runStore,
                              com.jujin.harness.market.service.UniverseSnapshotService universe,
                              com.jujin.harness.market.store.FundamentalsStore fundamentals,
                              @Symbol("${backtest.job.keep:20}") int keepJobs,
                              com.jujin.harness.factor.score.CustomScoringProfileStore profileStore,
                              com.jujin.harness.factor.dsl.FactorDslRegistry dslRegistry,
                              com.jujin.harness.factor.score.CustomFactorScorer customScorer,
                              com.jujin.harness.factor.panel.CustomFactorPanelStore customPanelStore,
                              com.jujin.harness.strategy.spec.StrategyRegistry strategyRegistry) {
        this.engine = engine;
        this.marketData = marketData;
        this.serializer = serializer;
        this.eventBus = eventBus;
        this.keepJobs = keepJobs > 0 ? keepJobs : 20;
        this.quota = com.jujin.harness.kernel.BackgroundTaskQuota.forKind(
            com.jujin.harness.kernel.BackgroundTaskMetrics.BACKTEST);
        this.registry = registry;
        this.runStore = runStore;
        this.profileStore = profileStore;
        this.dslRegistry = dslRegistry;
        this.customScorer = customScorer;
        this.customPanelStore = customPanelStore;
        this.strategyRegistry = strategyRegistry;
        this.universe = universe;
        this.fundamentals = fundamentals;
        // 插件注册表内容观测移到 RuntimeHook.start（2026-11-19 S4：@SubModule 声明式
        // 注册后插件是 deferred drain 期构造——构造期读 all() 会撞"仍发布中"）。
    }

    // ── 执行构造（同步端点与 job 共用；策略构造从 handler 收敛至此）──────────

    /**
     * 执行一轮回测。调用方负责 BacktestGuard 租约（同步端点与 job 线程各自包）。
     *
     * @param p 参数：strategy/start/end/capital/warmupDays + 动量探索旋钮
     *          （trailingStop/reentryConfirmDays/bearExitConfirmDays/heldDailyScoring/
     *          weeklyTrendConfirm/baseLots/addProfit/addInterval/addMax/firstAddPct/
     *          stopLoss/trailing/trailingExit/fullExitBelow/wideStop）
     */
    /**
     * 策略 id 归一：**插件 id 精确命中优先**，否则按评分 profile 别名归一。
     *
     * <p>不能反过来：`aigu2` 若先走 {@code ScoringProfile.fromId} 会被归并成 `aigu`，
     * 回测于是静默跑成旧策略。别名（艾古/trend 等）仍按原语义落到 canonical profile。
     */
    static String canonicalStrategyId(String requested, java.util.List<String> pluginIds) {
        if (pluginIds.contains(requested)) return requested;
        var profile = com.jujin.harness.strategy.ScoringProfile.find(requested)
            .orElseThrow(() -> new IllegalArgumentException("未知策略 id: " + requested));
        if (!pluginIds.contains(profile.id())) {
            throw new IllegalArgumentException("策略 " + requested + " 归一到 " + profile.id()
                + "，但该插件未注册");
        }
        return profile.id();
    }

    static String canonicalStrategyId(String requested, StrategyPluginRegistry registry) {
        return canonicalStrategyId(requested, registry.all().stream()
            .map(com.jujin.harness.backtest.plugin.StrategyPlugin::id).toList());
    }

    /**
     * 回测启动校验复权因子覆盖：Aigu 取 460 天、批量面板取 400 天。
     * 起点回看早于因子覆盖起点时，缺失因子会被各路径吞成"无数据"，回测会
     * 静默完成成空/次新宇宙；这里直接 400，给出可操作的 start 下限。
     */
    private void validateFactorCoverage(LocalDate start, int warmupDays) {
        if (marketData == null) return;
        var first = marketData.factorCoverageStart().orElse(null);
        if (first == null) {
            throw new IllegalArgumentException(
                "本地没有复权因子数据，无法回测；请先运行 ensure_data 或全量补数");
        }
        int lookback = 460 + Math.max(0, warmupDays);
        LocalDate required = start.minusDays(lookback);
        if (required.isBefore(first)) {
            throw new IllegalArgumentException("回测起点 " + start + " 需要回看 " + lookback
                + " 天（到 " + required + "），早于复权因子覆盖起点 " + first
                + "；请把 start 调到 " + first.plusDays(lookback) + " 之后");
        }
    }

    public BacktestResult execute(Map<String, Object> p) throws Exception {
        var effective = applyStrategySpec(p);
        var pinned = resolveProfile(effective);
        if (pinned != null) {
            recordBacktestUsage("backtest:sync-"
                + java.util.UUID.randomUUID().toString().substring(0, 8), pinned);
        }
        return executePinned(effective, pinned);
    }

    /** 供多策略解析单个 StrategySpec（受控覆盖冲突/未知 spec → IAE）。 */
    Map<String, Object> resolveSpecParams(String specId, Map<String, Object> overrides) {
        if (strategyRegistry == null) {
            throw new IllegalArgumentException("策略注册表未配置: strategySpecId=" + specId);
        }
        return strategyRegistry.resolveBacktestParams(specId, overrides);
    }

    Map<String, Object> resolveStrategySpec(String specId, Map<String, Object> overrides) {
        return resolveSpecParams(specId, overrides);
    }

    /** strategySpecId 解析：有则返回 resolveBacktestParams 结果（未知/冲突 IAE→400），否则原 p。 */
    Map<String, Object> applyStrategySpec(Map<String, Object> p) {
        String specId = str(p, "strategySpecId", null);
        if (specId == null) return p;
        if (strategyRegistry == null) {
            throw new IllegalArgumentException("策略注册表未配置: strategySpecId=" + specId);
        }
        return strategyRegistry.resolveBacktestParams(specId, p);
    }

    /** 解析并校验 profileId/profileFingerprint 与 custom ref 可运行性；未提供 profileId 返回 null。 */
    PinnedProfile resolveProfile(Map<String, Object> p) {
        String profileId = str(p, "profileId", null);
        String fp = str(p, "profileFingerprint", null);
        boolean hasId = profileId != null && !profileId.isBlank();
        boolean hasFp = fp != null && !fp.isBlank();
        if (!hasId) {
            if (hasFp) throw new IllegalArgumentException(
                "profileFingerprint 需要同时提供 profileId（画像指纹无法单独定位画像）");
            if (p != null && p.get("params") != null) {
                Map<String, Object> stray = parseParams(p.get("params"));
                if (!stray.isEmpty()) {
                    throw new IllegalArgumentException(
                        "params 需要同时提供 profileId（画像参数无法单独生效）");
                }
            }
            return null;
        }
        if (profileStore == null) {
            throw new IllegalArgumentException("画像存储未配置，无法解析画像 profileId=" + profileId);
        }
        var profile = profileStore.get(profileId.strip());
        if (profile == null) {
            throw new IllegalArgumentException("画像不存在: profileId=" + profileId);
        }
        String actual = com.jujin.harness.factor.score.CustomScoringProfileStore
            .fingerprint(profile);
        if (hasFp && !actual.equals(fp.strip())) {
            throw new IllegalArgumentException("画像指纹不匹配: profileId=" + profileId
                + "（期望 " + fp.strip() + "，当前 " + actual + "）");
        }
        if (dslRegistry == null) {
            throw new IllegalArgumentException("因子注册表未配置，无法校验画像自定义因子: profileId="
                + profileId);
        }
        if (customScorer == null || customPanelStore == null) {
            throw new IllegalArgumentException(
                "自定义画像评分依赖未配置（scorer/panels）: profileId=" + profileId);
        }
        Map<String, Object> rawParams = parseParams(p != null ? p.get("params") : null);
        var pin = com.jujin.harness.factor.score.CustomProfilePin.of(profile, dslRegistry,
            rawParams);
        return new PinnedProfile(profile, pin, pin.paramsByRef());
    }

    void recordBacktestUsage(String subjectRef, PinnedProfile pinned) {
        if (pinned == null || dslRegistry == null) return;
        try {
            var refs = new java.util.ArrayList<String>();
            for (String k : pinned.profile().weights().keySet()) {
                if (k != null && k.startsWith("custom:")) refs.add(k);
            }
            dslRegistry.recordUsage("backtest-run", subjectRef, refs, false);
        } catch (RuntimeException e) {
            LOG.warn("回测引用登记失败（{}）: {}", subjectRef, e.getMessage());
        }
    }

    /** params 解析统一委托 FactorParams（与筛选/工具同口径）。 */
    static Map<String, Object> parseParams(Object raw) {
        return com.jujin.harness.app.factor.FactorParams.parse(raw);
    }

    /** 包可见：供多策略复用已 pin 的画像快照；usage 由调用方在结果落盘成功后登记。 */
    BacktestResult executePinned(Map<String, Object> p, PinnedProfile pinned) throws Exception {
        // 分析层按需预热：重计算入口才检查/触发（无定时任务）；本次先走 SQLite，不等待。
        com.jujin.harness.market.analytics.AnalyticsWarmup.request("backtest");
        if (p != null && str(p, "strategySpecId", null) != null) {
            if (pinned != null) {
                throw new IllegalArgumentException("strategySpecId 不能与已解析 profile 同时使用");
            }
            p = applyStrategySpec(p);
            pinned = resolveProfile(p);
        }
        if (pinned == null) pinned = resolveProfile(p);
        PinnedProfile resolved = pinned;
        String strategyId = str(p, "strategy", "momentum");
        // 插件 id 精确命中优先（aigu2 这类新策略不能先被评分别名归并成 aigu）；
        // 其余别名（艾古/trend 等）仍按评分 profile 归一。
        var plugins = registry.all();
        String canonical = plugins == null || plugins.isEmpty()
            // 测试替身/精简容器可能没有插件清单：按请求 id 原样交给 require 校验
            ? strategyId
            : canonicalStrategyId(strategyId,
                plugins.stream().map(pl -> pl.id()).toList());
        boolean valueStrategy = "value".equals(canonical);
        LocalDate start = LocalDate.parse(str(p, "start", "2025-01-01"));
        LocalDate end = LocalDate.parse(str(p, "end", com.jujin.harness.market.TimeUtils.nowCn().toString()));
        double capital = dbl(p, "capital", 1_000_000);
        int warmupDays = intV(p, "warmupDays", 0);
        double maxDrawdownPct = dbl(p, "maxDrawdown", BacktestConfig.DEFAULT_MAX_DRAWDOWN_PCT);
        if (maxDrawdownPct > 1) maxDrawdownPct /= 100.0; // 允许传 20 表示 20%
        validateFactorCoverage(start, warmupDays);

        // 策略构造收敛到插件: 宿主只按规范 id 取插件, 不直接 new 具体策略
        var descriptor = (StrategyProvider) registry.require(canonical);
        var tradingStrategy = descriptor.createStrategy();
        if (tradingStrategy instanceof com.jujin.harness.strategy.momentum.MomentumStrategy ms) {
            ms.withTrailingStop(intV(p, "trailingStop", 1) != 0)
                .withReentryConfirmTradingDays(intV(p, "reentryConfirmDays", 0))
                .withBearExitConfirmTradingDays(intV(p, "bearExitConfirmDays", 3));
        }

        var config = new BacktestConfig(start, end, capital, descriptor.benchmarkCode(),
            warmupDays, maxDrawdownPct);
        // 插件声明自己的 heldDailyScoring 默认（value/aigu/aigu2=false，动量/成长=true）；
        // 宿主只在请求显式给出时覆盖，避免把插件默认悄悄改成另一种行为。
        Integer explicitHeld = intOrNull(p, "heldDailyScoring");
        var provider = descriptor.createScoringProvider(tradingStrategy);
        if (resolved != null) {
            if (customScorer == null || customPanelStore == null) {
                throw new IllegalArgumentException(
                    "自定义画像评分依赖未配置（scorer/panels）: profileId=" + resolved.profile().id());
            }
            provider = provider.withCustomScoring(resolved.profile(), customScorer,
                customPanelStore, resolved.params());
        }
        if (explicitHeld != null) provider.withHeldDailyScoring(explicitHeld != 0);
        provider.withCounterStrikeBuyBack(!valueStrategy);
        // Default comes from TradingStrategy.weeklyTrendConfirm() (momentum only);
        // only an explicit request knob may override it. Do not guess by strategy id.
        Integer explicitWeekly = intOrNull(p, "weeklyTrendConfirm");
        if (explicitWeekly != null) provider.withWeeklyTrendConfirm(explicitWeekly != 0);
        // 单策略回测此前逐日 ensurePanel，重载 400 日全市场；改为回测前滚动批量预构建。
        // 面板未启用时 no-op，仍走原实时路径。
        provider.warmPanels(config.startDate(), config.endDate());
        var base = descriptor.pyramid();
        var pyramid = new BacktestPortfolio.PyramidParams(
            intV(p, "baseLots", base.baseLots()),
            dbl(p, "addProfit", base.addProfitPct()),
            intV(p, "addInterval", base.addIntervalDays()),
            intV(p, "addMax", base.addMax()),
            dbl(p, "firstAddPct", base.firstAddPct()),
            dbl(p, "stopLoss", base.stopLossPct()),
            dbl(p, "trailing", base.trailingPct()),
            dbl(p, "trailingExit", base.trailingExitPct()),
            dbl(p, "fullExitBelow", base.trailingFullExitBelowPct()),
            dbl(p, "wideStop", base.wideStopLossPct()));
        var portfolio = new BacktestPortfolio(config.initialCapital(),
            descriptor.singleMaxPct() / 100.0,
            descriptor.cashBufferPct() / 100.0,
            valueStrategy, null, pyramid);
        BacktestResult result = engine.runPipelined(config, provider, marketData, portfolio, eventBus);
        if (universe != null) {
            result = result.withUniverseCoverage(
                universe.coverage(config.startDate(), config.endDate()));
        }
        if (marketData != null) {
            var factorCoverage = marketData.factorCoverage(
                config.startDate(), config.endDate());
            result = result.withFactorCoverage(factorCoverage);
            if (factorCoverage.status() == com.jujin.harness.market.service.FactorCoverage.Status.PARTIAL) {
                LOG.warn("回测逐股因子覆盖不足: {} missing sample={}",
                    factorCoverage.note(), factorCoverage.missingSample());
            }
        }
        if (fundamentals != null) {
            result = result.withDataAccessMetrics(java.util.Map.of(
                "fundamentalsReplay", fundamentals.replayCoverage().toJson()));
        }
        if (resolved != null) {
            result = result.withProfilePin(resolved.pin().toJson());
        }
        return result;
    }

    // ── Job 生命周期 ────────────────────────────────────────

    /**
     * 提交回测 job（202 语义）。Guard 忙或维护中抛 {@link IllegalStateException}（409 由路由翻译）。
     */
    public Job submit(Map<String, Object> p) {
        String requestedSpecRef = str(p, "strategySpecId", null);
        final Map<String, Object> effective = applyStrategySpec(p);
        p = effective;
        if (BacktestGuard.isRunning()) {
            throw new IllegalStateException("回测已在运行中 — 组合回测串行执行，请等待完成");
        }
        // 维护窗口（DataPack 导入）内拒绝新 job——分钟级回测与换库竞争（2026-11-18-R2 A1）
        if (com.jujin.harness.app.ops.MaintenanceGuard.active()) {
            throw new IllegalStateException(
                "系统维护中（" + com.jujin.harness.app.ops.MaintenanceGuard.reason() + "），请稍后重试");
        }
        // 画像同步校验：未知/指纹不匹配/不可运行 ref 在创建 job 之前抛 IAE（handler → 400）。
        var pinned = resolveProfile(p);
        var lease = quota.tryAcquire();
        if (!lease.acquired()) {
            throw new IllegalStateException("too_fast".equals(lease.reason())
                ? "回测提交过快 — 请稍后重试（最小提交间隔限制）"
                : "已有回测正在运行中 — 组合回测串行执行，请等待完成");
        }
        String id = "bt-" + Long.toHexString(System.currentTimeMillis()) + "-"
            + java.util.UUID.randomUUID().toString().substring(0, 6);
        String strategyId = str(p, "strategy", "momentum");
        Job queued = new Job(id, strategyId,
            str(p, "start", "2025-01-01"), str(p, "end", com.jujin.harness.market.TimeUtils.nowCn().toString()),
            dbl(p, "capital", 1_000_000),
            "queued", java.time.Instant.now().toString(), null, null, null, requestedSpecRef);
        try {
            jobs.put(id, queued);
            if (pinned != null) jobProfiles.put(id, pinned);
            runStore.upsert(id, strategyId, queued.start(), queued.end(), queued.capital(),
                "queued", queued.submittedAt(), null, null, null, null, null,
                queued.strategySpecId());
            if (pinned != null) recordBacktestUsage("backtest:" + id, pinned);
            LOG.info("Backtest job {} submitted: {} {}→{}", id, strategyId, queued.start(), queued.end());
            Thread.ofVirtual().name("backtest-" + id).start(() -> runJob(id, effective, lease));
            return queued;
        } catch (RuntimeException e) {
            // 提交失败（落库/线程启动）必须归还配额，避免后续回测永久被拒。
            jobs.remove(id);
            jobProfiles.remove(id);
            lease.close();
            throw e;
        }
    }

    private void runJob(String id, Map<String, Object> p,
                        com.jujin.harness.kernel.BackgroundTaskQuota.Lease lease) {
        com.jujin.harness.kernel.BackgroundTaskMetrics.started(
            com.jujin.harness.kernel.BackgroundTaskMetrics.BACKTEST);
        try {
            runJobInner(id, p);
        } finally {
            jobProfiles.remove(id);
            var job = jobs.get(id);
            boolean completed = job != null && "completed".equals(job.status());
            if (completed) {
                com.jujin.harness.kernel.BackgroundTaskMetrics.completed(
                    com.jujin.harness.kernel.BackgroundTaskMetrics.BACKTEST);
            } else {
                com.jujin.harness.kernel.BackgroundTaskMetrics.failed(
                    com.jujin.harness.kernel.BackgroundTaskMetrics.BACKTEST);
            }
            lease.close();
        }
    }

    /** 测试/观测：后台回测配额。 */
    com.jujin.harness.kernel.BackgroundTaskQuota quota() { return quota; }

    /** 兼容旧反射测试：直接跑 job 体（无配额租约）。 */
    void runJob(String id, Map<String, Object> p) { runJobInner(id, p); }

    private void runJobInner(String id, Map<String, Object> p) {
        // 轮次 3 修复 H3：queued 窗口内被取消的 job 此前照常执行并把 cancelled
        // 状态覆盖回 running/completed，取消按钮实际无效且占满 BacktestGuard
        var current = jobs.get(id);
        if (current != null && "cancelled".equals(current.status())) {
            LOG.info("Backtest job {} skipped — cancelled before start", id);
            return;
        }
        if (BacktestGuard.isCollecting()) {
            LOG.info("Backtest job {} waiting for data collection to finish", id);
        }
        if (!BacktestGuard.beginAfterCollection(java.time.Duration.ofMinutes(30))) {
            String err = "回测/采集占用超时 — 请重试";
            runStore.upsert(id, j_strategyId(id), j_start(id), j_end(id), j_capital(id),
                "failed", j_submittedAt(id), java.time.Instant.now().toString(),
                null, null, null, err, j_specId(id));
            update(id, j -> new Job(j.id(), j.strategyId(), j.start(), j.end(), j.capital(),
                "failed", j.submittedAt(), java.time.Instant.now().toString(), null,
                err, j.strategySpecId()));
            return;
        }
        try {
            runJobUnderLease(id, p);
        } finally {
            BacktestGuard.end();
            trim();
        }
    }

    /**
     * job 执行体全程持维护 lease——维护窗口的排空必须能看到分钟级回测在途
     * （2026-11-18-R2 A1：submit 后异步起跑，只挡 submit 不够）。
     */
    private final Object jobStateLock = new Object();

    private boolean beginRunning(String id) {
        synchronized (jobStateLock) {
            var cur = jobs.get(id);
            if (cur != null && "cancelled".equals(cur.status())) return false;
            update(id, j -> new Job(j.id(), j.strategyId(), j.start(), j.end(), j.capital(),
                "running", j.submittedAt(), null, null, null, j.strategySpecId()));
            runStore.upsert(id, j_strategyId(id), j_start(id), j_end(id), j_capital(id),
                "running", j_submittedAt(id), null, null, null, null, null, j_specId(id));
            return true;
        }
    }

    private void runJobUnderLease(String id, Map<String, Object> p) {
        if (!beginRunning(id)) {
            LOG.info("Backtest job {} skipped — cancelled before running", id);
            return;
        }
        try {
            var pinned = jobProfiles.get(id);
            BacktestResult r = com.jujin.harness.app.ops.MaintenanceGuard.withLease(
                "backtest " + id, () -> executePinned(p, pinned));
            var persisted = serializer.persistWithDigest(r, id);
            String resultFile = persisted.path();
            var m = r.metrics();
            var metrics = new com.jujin.harness.market.store.BacktestRunRepository.Metrics(
                m != null ? m.totalReturn() : null,
                m != null ? m.maxDrawdown() : null,
                m != null ? m.sharpe() : null,
                m != null ? m.winRate() : null,
                m != null ? m.totalTrades() : null);
            // 风控提前终止不是 completed：保留 stopped 状态和截断信息，避免把
            // 短观察期指标当成完整区间结果参与排名。
            boolean stopped = r.outcome() != null && r.outcome().truncated();
            String status = stopped ? "stopped" : "completed";
            // 先落库再发布内存终态：观测到 completed/stopped 的调用方立即查 runStore
            // 必须已看到终态行（否则存在内存/DB 短暂分叉窗口）。
            runStore.upsert(id, j_strategyId(id), j_start(id), j_end(id), j_capital(id),
                status, j_submittedAt(id), java.time.Instant.now().toString(),
                metrics, resultFile, persisted.sha256(), null, j_specId(id));
            update(id, j -> new Job(j.id(), j.strategyId(), j.start(), j.end(), j.capital(),
                status, j.submittedAt(), java.time.Instant.now().toString(),
                r.toJson(), null, j.strategySpecId()));
            LOG.info("Backtest job {} {} resultSha256={} (observed {}→{})", id, status,
                persisted.sha256(),
                r.outcome() != null ? r.outcome().observedStart() : "?",
                r.outcome() != null ? r.outcome().observedEnd() : "?");
        } catch (com.jujin.harness.app.ops.MaintenanceGuard.MaintenanceRejectedException e) {
            // queued 窗口内进入维护：job 落 failed 而不是静默消失
            LOG.warn("Backtest job {} rejected by maintenance window", id);
            runStore.upsert(id, j_strategyId(id), j_start(id), j_end(id), j_capital(id),
                "failed", j_submittedAt(id), java.time.Instant.now().toString(),
                null, null, null, e.getMessage(), j_specId(id));
            update(id, j -> new Job(j.id(), j.strategyId(), j.start(), j.end(), j.capital(),
                "failed", j.submittedAt(), java.time.Instant.now().toString(), null, e.getMessage(),
                j.strategySpecId()));
        } catch (Exception e) {
            LOG.error("Backtest job {} failed: {}", id, e.getMessage(), e);
            runStore.upsert(id, j_strategyId(id), j_start(id), j_end(id), j_capital(id),
                "failed", j_submittedAt(id), java.time.Instant.now().toString(),
                null, null, null, e.getMessage(), j_specId(id));
            update(id, j -> new Job(j.id(), j.strategyId(), j.start(), j.end(), j.capital(),
                "failed", j.submittedAt(), java.time.Instant.now().toString(), null, e.getMessage(),
                j.strategySpecId()));
        }
    }

    /** 取消：queued 可取消；running 不可（引擎无中断点，取消标记徒增歧义）。 */
    public boolean cancel(String id) {
        AtomicReference<Job> ref = new AtomicReference<>();
        synchronized (jobStateLock) {
            jobs.computeIfPresent(id, (k, j) -> {
                if ("queued".equals(j.status())) {
                    ref.set(new Job(j.id(), j.strategyId(), j.start(), j.end(), j.capital(),
                        "cancelled", j.submittedAt(), java.time.Instant.now().toString(), null, null,
                        j.strategySpecId()));
                    runStore.upsert(j.id(), j.strategyId(), j.start(), j.end(), j.capital(),
                        "cancelled", j.submittedAt(), java.time.Instant.now().toString(),
                        null, null, null, null, j.strategySpecId());
                    return ref.get();
                }
                return j;
            });
        }
        // 只有真正走了 queued→cancelled 分支 ref 才会被 set。job 存在但已是
        // running/failed/cancelled 时 computeIfPresent 同样返回非 null——不能用
        // 「返回非 null」判定成功（此前 ref.get() 为 null 直接 NPE，run 44360661420）。
        Job cancelled = ref.get();
        if (cancelled != null) {
            LOG.info("Backtest job {} cancelled (was queued)", id);
            return true;
        }
        return false;
    }

    public java.util.Optional<Job> get(String id) {
        var j = jobs.get(id);
        if (j != null) return java.util.Optional.of(j);
        // 内存淘汰后（重启/超 keepJobs）从库回落 — 凭据跨重启有效
        return runStore.findById(id).map(row -> dbToJob(row, true));
    }

    private static Job dbToJob(Map<String, Object> row) {
        return dbToJob(row, false);
    }

    private static double parseCapital(Object v) {
        if (v == null) return 0.0;
        try {
            double d = Double.parseDouble(String.valueOf(v));
            return Double.isFinite(d) ? d : 0.0;
        } catch (RuntimeException e) {
            LOG.warn("Backtest row capital 非法，降级 0: {}", v);
            return 0.0;
        }
    }

    private static Job dbToJob(Map<String, Object> row, boolean loadResult) {
        Map<String, Object> result = null;
        if (loadResult) {
            result = loadResultFile(row);
        }
        return new Job(
            (String) row.get("id"),
            (String) row.get("strategy_id"),
            (String) row.get("start_date"),
            (String) row.get("end_date"),
            parseCapital(row.get("capital")),
            (String) row.get("status"),
            (String) row.get("submitted_at"),
            (String) row.get("finished_at"),
            result,
            (String) row.get("error"),
            (String) row.get("strategy_spec_id"));
    }

    private static Map<String, Object> loadResultFile(Map<String, Object> row) {
        Object fileObj = row.get("result_file");
        if (fileObj == null || String.valueOf(fileObj).isBlank()) return null;
        java.nio.file.Path f = null;
        try {
            f = java.nio.file.Path.of(String.valueOf(fileObj));
            if (!java.nio.file.Files.isRegularFile(f)) {
                LOG.warn("Backtest result file missing: {}", f);
                return null;
            }
            byte[] bytes = java.nio.file.Files.readAllBytes(f);
            String expected = row.get("content_hash") == null ? null
                : String.valueOf(row.get("content_hash")).strip();
            // 安全策略：无 content_hash 无法校验完整性 → 拒绝恢复并 WARN（旧行 result 为 null 保持兼容）
            if (expected == null || expected.isBlank()) {
                LOG.warn("Backtest result file {} 缺少 content_hash，拒绝恢复", f);
                return null;
            }
            String actual = sha256Hex(bytes);
            if (!expected.equalsIgnoreCase(actual)) {
                LOG.warn("Backtest result hash mismatch for {} (expected {}, actual {})",
                    f, expected, actual);
                return null;
            }
            var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
            return obj == null ? null : obj.toMap();
        } catch (Exception e) {
            LOG.warn("Backtest result file corrupt/unreadable {}: {}", f, e.getMessage());
            return null;
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
            var sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private String j_specId(String id) {
        var j = jobs.get(id);
        return j != null ? j.strategySpecId() : null;
    }

    private String j_strategyId(String id) {
        var j = jobs.get(id); return j != null ? j.strategyId() : "";
    }

    private String j_start(String id) {
        var j = jobs.get(id); return j != null ? j.start() : "";
    }

    private String j_end(String id) {
        var j = jobs.get(id); return j != null ? j.end() : "";
    }

    private double j_capital(String id) {
        var j = jobs.get(id); return j != null ? j.capital() : 0;
    }

    private String j_submittedAt(String id) {
        var j = jobs.get(id); return j != null ? j.submittedAt()
            : java.time.Instant.now().toString();
    }

    /** 最近 job（新→旧，上限 keepJobs；内存 + 库合并去重——凭据跨重启可列）。 */
    /** 仅返回可排名结果（completed 且未被风控截断）。 */
    public List<Job> listRankable() {
        return list().stream().filter(Job::rankingEligible).toList();
    }

    public List<Job> list() {
        var merged = new java.util.LinkedHashMap<String, Job>();
        for (Job j : jobs.values()) merged.put(j.id(), j);   // 内存优先（状态更新）
        for (Map<String, Object> row : runStore.listRecent(keepJobs)) {
            String id = (String) row.get("id");
            merged.putIfAbsent(id, dbToJob(row));
        }
        return merged.values().stream()
            .sorted(java.util.Comparator.comparing(Job::submittedAt).reversed())
            .limit(keepJobs)
            .toList();
    }

    private void update(String id, java.util.function.Function<Job, Job> fn) {
        // 轮次 3 修复 H3（续）：cancelled 是终态——任何回写不得覆盖
        // （queued→running 的竞窗内取消后，runJob 的状态迁移不得复活取消单）
        jobs.computeIfPresent(id, (k, j) ->
            "cancelled".equals(j.status()) ? j : fn.apply(j));
    }

    private void trim() {
        var sorted = jobs.values().stream()
            .sorted(java.util.Comparator.comparing(Job::submittedAt).reversed())
            .toList();
        for (int i = keepJobs; i < sorted.size(); i++) jobs.remove(sorted.get(i).id());
    }

    // ── 参数读取（Map 版 intParam/dblParam，与原 handler 同默认值）────────────

    private static String str(Map<String, Object> p, String k, String def) {
        Object v = p != null ? p.get(k) : null;
        return v == null || String.valueOf(v).isBlank() ? def : String.valueOf(v);
    }

    private static int intV(Map<String, Object> p, String k, int def) {
        Object v = p != null ? p.get(k) : null;
        if (v instanceof Number n) return n.intValue();
        try { return v != null ? Integer.parseInt(String.valueOf(v)) : def; }
        catch (NumberFormatException e) { return def; }
    }

    /** 可选整数：缺省/空串返回 null（用于“插件默认优先、显式参数覆盖”的旋钮）。 */
    private static Integer intOrNull(Map<String, Object> p, String k) {
        Object v = p != null ? p.get(k) : null;
        if (v == null || String.valueOf(v).isBlank()) return null;
        if (v instanceof Number n) return n.intValue();
        try { return Integer.parseInt(String.valueOf(v)); }
        catch (NumberFormatException e) { return null; }
    }

    private static double dbl(Map<String, Object> p, String k, double def) {
        Object v = p != null ? p.get(k) : null;
        if (v instanceof Number n) return n.doubleValue();
        try { return v != null ? Double.parseDouble(String.valueOf(v)) : def; }
        catch (NumberFormatException e) { return def; }
    }
}
