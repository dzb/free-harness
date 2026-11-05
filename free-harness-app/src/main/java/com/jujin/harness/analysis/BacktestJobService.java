package com.jujin.harness.analysis;

import com.jujin.harness.backtest.BacktestConfig;
import com.jujin.harness.backtest.BacktestEngine;
import com.jujin.harness.backtest.BacktestGuard;
import com.jujin.harness.backtest.BacktestResult;
import com.jujin.harness.backtest.BacktestSerializer;
import com.jujin.harness.backtest.StrategyPlugin;
import com.jujin.harness.backtest.PortfolioManager;
import com.jujin.harness.strategy.runtime.StrategyDescriptor;
import com.jujin.harness.backtest.StrategyPluginRegistry;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.harness.strategy.runtime.KlineMarketDataAccess;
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
public final class BacktestJobService {

    private static final Logger LOG = LoggerFactory.getLogger(BacktestJobService.class);

    /** Job 快照 — result 仅 completed 时非空（BacktestResult.toJson 全量）。 */
    public record Job(String id, String strategyId, String start, String end, double capital,
                      String status, String submittedAt, String finishedAt,
                      Map<String, Object> result, String error) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("id", id);
            m.put("strategyId", strategyId);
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
    private final KlineMarketDataAccess marketData;
    private final BacktestSerializer serializer;
    private final com.jujin.freeway.ioc.event.EventBus eventBus;
    private final StrategyPluginRegistry registry;
    private final ConcurrentHashMap<String, Job> jobs = new ConcurrentHashMap<>();
    private final int keepJobs;

    @Inject
    public BacktestJobService(BacktestEngine engine, KlineMarketDataAccess marketData,
                              BacktestSerializer serializer,
                              EventBus eventBus,
                              StrategyPluginRegistry registry,
                              @Symbol("${backtest.job.keep:20}") int keepJobs) {
        this.engine = engine;
        this.marketData = marketData;
        this.serializer = serializer;
        this.eventBus = eventBus;
        this.keepJobs = keepJobs > 0 ? keepJobs : 20;
        this.registry = registry;
        // 可观测：策略插件注册表内容（空表 = 装配断裂，第一时间暴露而不是提交时才发现）
        LOG.info("Strategy plugins registered: {}",
            registry.all().stream().map(StrategyPlugin::id).toList());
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
    public BacktestResult execute(Map<String, Object> p) throws Exception {
        String strategyId = str(p, "strategy", "momentum");
        String canonical = com.jujin.harness.strategy.StrategyDef.fromId(strategyId).id();
        boolean valueStrategy = "value".equals(canonical);
        LocalDate start = LocalDate.parse(str(p, "start", "2025-01-01"));
        LocalDate end = LocalDate.parse(str(p, "end", LocalDate.now().toString()));
        double capital = dbl(p, "capital", 1_000_000);
        int warmupDays = intV(p, "warmupDays", 0);

        // 策略构造收敛到插件: 宿主只按规范 id 取插件, 不直接 new 具体策略
        var descriptor = (StrategyDescriptor) registry.require(canonical);
        var tradingStrategy = descriptor.createStrategy();
        if (tradingStrategy instanceof com.jujin.harness.strategy.momentum.MomentumStrategy ms) {
            ms.withTrailingStop(intV(p, "trailingStop", 1) != 0)
                .withReentryConfirmTradingDays(intV(p, "reentryConfirmDays", 0))
                .withBearExitConfirmTradingDays(intV(p, "bearExitConfirmDays", 3));
        }

        var config = new BacktestConfig(start, end, capital, descriptor.benchmarkCode(), warmupDays);
        var provider = descriptor.createScoringProvider(tradingStrategy)
            .withHeldDailyScoring(intV(p, "heldDailyScoring", valueStrategy ? 0 : 1) != 0)
            .withCounterStrikeBuyBack(!valueStrategy)
            .withWeeklyTrendConfirm(intV(p, "weeklyTrendConfirm",
                "garp".equals(canonical) ? 1 : 0) != 0);
        var base = descriptor.pyramid();
        var pyramid = new PortfolioManager.PyramidParams(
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
        var portfolio = new PortfolioManager(config.initialCapital(),
            descriptor.singleMaxPct() / 100.0,
            descriptor.cashBufferPct() / 100.0,
            valueStrategy, null, pyramid);
        return engine.runPipelined(config, provider, marketData, portfolio, eventBus);
    }

    // ── Job 生命周期 ────────────────────────────────────────

    /**
     * 提交回测 job（202 语义）。Guard 忙时抛 {@link IllegalStateException}（409 由路由翻译）。
     */
    public Job submit(Map<String, Object> p) {
        if (BacktestGuard.isRunning()) {
            throw new IllegalStateException("回测已在运行中 — 组合回测串行执行，请等待完成");
        }
        String id = "bt-" + Long.toHexString(System.currentTimeMillis()) + "-"
            + java.util.UUID.randomUUID().toString().substring(0, 6);
        String strategyId = str(p, "strategy", "momentum");
        Job queued = new Job(id, strategyId,
            str(p, "start", "2025-01-01"), str(p, "end", LocalDate.now().toString()),
            dbl(p, "capital", 1_000_000),
            "queued", java.time.Instant.now().toString(), null, null, null);
        jobs.put(id, queued);
        LOG.info("Backtest job {} submitted: {} {}→{}", id, strategyId, queued.start(), queued.end());
        Thread.ofVirtual().name("backtest-" + id).start(() -> runJob(id, p));
        return queued;
    }

    private void runJob(String id, Map<String, Object> p) {
        if (!BacktestGuard.begin()) {
            update(id, j -> new Job(j.id(), j.strategyId(), j.start(), j.end(), j.capital(),
                "failed", j.submittedAt(), java.time.Instant.now().toString(), null,
                "回测执行权被抢占（single-flight）— 请重试"));
            return;
        }
        update(id, j -> new Job(j.id(), j.strategyId(), j.start(), j.end(), j.capital(),
            "running", j.submittedAt(), null, null, null));
        try {
            BacktestResult r = execute(p);
            serializer.persist(r);
            update(id, j -> new Job(j.id(), j.strategyId(), j.start(), j.end(), j.capital(),
                "completed", j.submittedAt(), java.time.Instant.now().toString(),
                r.toJson(), null));
            LOG.info("Backtest job {} completed", id);
        } catch (Exception e) {
            LOG.error("Backtest job {} failed: {}", id, e.getMessage(), e);
            update(id, j -> new Job(j.id(), j.strategyId(), j.start(), j.end(), j.capital(),
                "failed", j.submittedAt(), java.time.Instant.now().toString(), null, e.getMessage()));
        } finally {
            BacktestGuard.end();
            trim();
        }
    }

    /** 取消：queued 可取消；running 不可（引擎无中断点，取消标记徒增歧义）。 */
    public boolean cancel(String id) {
        AtomicReference<Job> ref = new AtomicReference<>();
        boolean updated = jobs.computeIfPresent(id, (k, j) -> {
            if ("queued".equals(j.status())) {
                ref.set(new Job(j.id(), j.strategyId(), j.start(), j.end(), j.capital(),
                    "cancelled", j.submittedAt(), java.time.Instant.now().toString(), null, null));
                return ref.get();
            }
            return j;
        }) != null;
        if (updated && "cancelled".equals(ref.get().status())) {
            LOG.info("Backtest job {} cancelled (was queued)", id);
            return true;
        }
        return false;
    }

    public java.util.Optional<Job> get(String id) {
        return java.util.Optional.ofNullable(jobs.get(id));
    }

    /** 最近 job（新→旧，上限 KEEP_JOBS）。 */
    public List<Job> list() {
        return jobs.values().stream()
            .sorted(java.util.Comparator.comparing(Job::submittedAt).reversed())
            .limit(keepJobs)
            .toList();
    }

    private void update(String id, java.util.function.Function<Job, Job> fn) {
        jobs.computeIfPresent(id, (k, j) -> fn.apply(j));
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

    private static double dbl(Map<String, Object> p, String k, double def) {
        Object v = p != null ? p.get(k) : null;
        if (v instanceof Number n) return n.doubleValue();
        try { return v != null ? Double.parseDouble(String.valueOf(v)) : def; }
        catch (NumberFormatException e) { return def; }
    }
}
