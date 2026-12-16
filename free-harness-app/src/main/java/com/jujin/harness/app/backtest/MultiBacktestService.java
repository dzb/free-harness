package com.jujin.harness.app.backtest;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.backtest.guard.BacktestGuard;
import com.jujin.harness.backtest.plugin.StrategyPluginRegistry;
import com.jujin.harness.backtest.report.BacktestResultWriter;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.strategy.BatchFactorPipeline;
import com.jujin.harness.strategy.plugin.StrategyProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 多策略回测编排 — 先按各策略的评分刷新间隔求**调仓日期并集**，
 * 一次性把面板构建好，再逐策略跑回测。
 *
 * <p>为什么先求并集：
 * <ul>
 *   <li>价值策略每 20 个交易日刷新一次，动量/GARP/AIGU 每 5 个交易日；</li>
 *   <li>直接顺序跑，第一个策略只填自己用到的日期，后续策略仍会为其它日期冷启动；</li>
 *   <li>先构建并集，四个策略共享全部面板，冷启动只付一次批量装载成本。</li>
 * </ul>
 *
 * <p>面板关闭时退化为顺序单策略运行（日志明确记录），不静默假装有加速。
 */
public final class MultiBacktestService {

    private static final Logger LOG = LoggerFactory.getLogger(MultiBacktestService.class);
    private static final int MAX_STRATEGIES = 8;

    private final BacktestRunService runService;
    private final BacktestResultWriter serializer;
    private final StrategyPluginRegistry registry;
    private final BatchFactorPipeline pipeline;
    private final AtomicReference<Job> current = new AtomicReference<>();

    @Inject
    public MultiBacktestService(BacktestRunService runService,
                                BacktestResultWriter serializer,
                                StrategyPluginRegistry registry,
                                BatchFactorPipeline pipeline) {
        this.runService = runService;
        this.serializer = serializer;
        this.registry = registry;
        this.pipeline = pipeline;
    }

    public Job submit(Map<String, Object> params) {
        if (str(params, "strategySpecId", null) != null) {
            throw new IllegalArgumentException("多策略回测暂不支持 strategySpecId（请用 profileId/strategies）");
        }
        var strategies = parseStrategies(params);
        // 画像/profileFingerprint/params 校验在创建 job/登记 usage 之前同步完成（IAE → 400）。
        var pinned = runService.resolveProfile(params);
        if (BacktestGuard.isRunning()) {
            throw new IllegalStateException("回测已在运行中 — 组合回测串行执行，请等待完成");
        }
        if (com.jujin.harness.app.ops.MaintenanceGuard.active()) {
            throw new IllegalStateException("系统维护中（"
                + com.jujin.harness.app.ops.MaintenanceGuard.reason() + "），请稍后重试");
        }
        String start = str(params, "start", "2025-01-01");
        String end = str(params, "end", com.jujin.harness.market.TimeUtils.nowCn().toString());
        double capital = dbl(params, "capital", 1_000_000);
        var job = new Job("mb-" + UUID.randomUUID().toString().substring(0, 8),
            strategies, start, end, capital, Instant.now().toString(), pinned);
        current.set(job);
        Thread.ofVirtual().name("multi-backtest-" + job.id).start(() -> run(job, params));
        return job;
    }

    public Job get(String id) {
        var j = current.get();
        return j != null && j.id.equals(id) ? j : null;
    }

    private void run(Job job, Map<String, Object> params) {
        if (BacktestGuard.isCollecting()) {
            LOG.info("MultiBacktest {} waiting for data collection to finish", job.id);
        }
        if (!BacktestGuard.beginAfterCollection(java.time.Duration.ofMinutes(30))) {
            job.fail("回测/采集占用超时 — 请重试");
            return;
        }
        try {
            com.jujin.harness.app.ops.MaintenanceGuard.withLease(
                "backtest-multi " + job.id, () -> { execute(job, params); return null; });
        } catch (Exception e) {
            LOG.error("MultiBacktest {} failed: {}", job.id, e.getMessage(), e);
            job.fail(e.getMessage());
        } finally {
            BacktestGuard.end();
        }
    }

    private void execute(Job job, Map<String, Object> params) {
        long t0 = System.nanoTime();
        job.status = "running";

        // ── Phase 1: 各策略评分日期并集 → 面板预热 ──
        var days = tradingDays(LocalDate.parse(job.start), LocalDate.parse(job.end));
        var intervals = new LinkedHashMap<String, Integer>();
        for (String sid : job.strategies) {
            var strategy = ((StrategyProvider) registry.require(sid)).createStrategy();
            intervals.put(sid, Math.max(1, strategy.scoreRefreshInterval()));
        }
        var union = unionScoringDates(days, intervals);
        job.panelEnabled = pipeline.panelEnabled();
        job.scoringDates = union.size();
        if (job.panelEnabled) {
            job.phase = "panel";
            long p0 = System.nanoTime();
            pipeline.ensurePanels(union, 90, d -> {
                job.currentDate = d.toString();
                job.panelDone++;
            });
            job.panelMs = (System.nanoTime() - p0) / 1_000_000;
            LOG.info("MultiBacktest {}: panel warm {} dates in {}ms",
                job.id, union.size(), job.panelMs);
        } else {
            LOG.warn("MultiBacktest {}: factor.panel.enabled=false — 顺序运行，无面板加速", job.id);
        }

        // ── Phase 2: 逐策略回测 ──
        job.phase = "backtest";
        for (String sid : job.strategies) {
            job.currentStrategy = sid;
            long s0 = System.nanoTime();
            try {
                var p = new LinkedHashMap<>(params);
                p.put("strategy", sid);
                var result = runService.executePinned(p, job.pinnedProfile);
                String file = serializer.persist(result, job.id + "-" + sid);
                runService.recordBacktestUsage("backtest:" + job.id + ":" + sid,
                    job.pinnedProfile);
                var m = result.metrics();
                var metrics = new LinkedHashMap<String, Object>();
                metrics.put("totalReturn", m != null ? m.totalReturn() : null);
                metrics.put("annualizedReturn", m != null ? m.annualizedReturn() : null);
                metrics.put("sharpe", m != null ? m.sharpe() : null);
                metrics.put("maxDrawdown", m != null ? m.maxDrawdown() : null);
                metrics.put("winRate", m != null ? m.winRate() : null);
                metrics.put("totalTrades", m != null ? m.totalTrades() : null);
                boolean stopped = result.outcome() != null && result.outcome().truncated();
                job.results.add(new StrategyResult(sid, stopped ? "stopped" : "completed",
                    (System.nanoTime() - s0) / 1_000_000, metrics, file,
                    stopped ? "回测被风控提前终止: " + result.outcome().stopReason() : null));
                job.completed++;
            } catch (Exception e) {
                LOG.error("MultiBacktest {} strategy {} failed: {}", job.id, sid, e.getMessage(), e);
                job.results.add(new StrategyResult(sid, "failed",
                    (System.nanoTime() - s0) / 1_000_000, Map.of(), null, e.getMessage()));
                job.failed++;
            }
        }

        job.elapsedMs = (System.nanoTime() - t0) / 1_000_000;
        job.status = job.failed > 0 && job.completed == 0 ? "failed" : "completed";
        job.finishedAt = Instant.now().toString();
        LOG.info("MultiBacktest {} done: {}/{} strategies in {}ms (panel {}ms)",
            job.id, job.completed, job.strategies.size(), job.elapsedMs, job.panelMs);
    }

    /**
     * 各策略评分刷新日期的并集。
     *
     * <p>与 {@code ScoringSignalProvider} 同口径：首日计算，此后
     * {@code tradingDaysBetween(prev, date) >= interval} 才刷新；区间计数含首尾，
     * 所以下一次刷新在 {@code index + interval - 1}。
     */
    static List<LocalDate> unionScoringDates(List<LocalDate> tradingDays,
                                             Map<String, Integer> intervals) {
        var out = new TreeSet<LocalDate>();
        for (int interval : intervals.values()) {
            int step = Math.max(1, interval - 1);
            for (int i = 0; i < tradingDays.size(); i += step) {
                out.add(tradingDays.get(i));
            }
        }
        return new ArrayList<>(out);
    }

    /** 交易日枚举（与 BacktestEngine 同口径：CN 日历 + 区间闭区间）。 */
    static List<LocalDate> tradingDays(LocalDate from, LocalDate to) {
        var out = new ArrayList<LocalDate>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) out.add(d);
        }
        return out;
    }

    private List<String> parseStrategies(Map<String, Object> params) {
        String raw = str(params, "strategies", "aigu,value,garp,momentum");
        var ids = new LinkedHashSet<String>();
        for (String s : raw.split(",")) {
            if (s.isBlank()) continue;
            ids.add(BacktestRunService.canonicalStrategyId(s.strip(), registry));
        }
        if (ids.isEmpty()) throw new IllegalArgumentException("strategies 不能为空");
        if (ids.size() > MAX_STRATEGIES) {
            throw new IllegalArgumentException("一次最多 " + MAX_STRATEGIES + " 个策略");
        }
        return List.copyOf(ids);
    }

    private static String str(Map<String, Object> p, String k, String dft) {
        var v = p.get(k);
        return v != null && !v.toString().isBlank() ? v.toString() : dft;
    }

    private static double dbl(Map<String, Object> p, String k, double dft) {
        var v = p.get(k);
        if (v == null) return dft;
        try { return Double.parseDouble(v.toString()); } catch (Exception e) { return dft; }
    }

    /** 单策略结果摘要。 */
    public record StrategyResult(String strategy, String status, long elapsedMs,
                                 Map<String, Object> metrics, String resultFile, String error) {
        Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("strategy", strategy);
            m.put("status", status);
            m.put("elapsedMs", elapsedMs);
            m.put("metrics", metrics);
            m.put("resultFile", resultFile);
            m.put("error", error);
            return m;
        }
    }

    /** 多策略异步任务状态。 */
    public static final class Job {
        public final String id;
        public final List<String> strategies;
        public final String start;
        public final String end;
        public final double capital;
        public final String submittedAt;
        /** submit 时固定的画像快照（含 pin）；无画像为 null。 */
        final BacktestRunService.PinnedProfile pinnedProfile;
        public final String profileId;
        public final String profileFingerprint;
        private final Map<String, Object> profilePin;
        public volatile String status = "queued";
        public volatile String phase = "queued";
        public volatile String currentStrategy;
        public volatile String currentDate;
        public volatile boolean panelEnabled;
        public volatile int scoringDates;
        public volatile int panelDone;
        public volatile long panelMs;
        public volatile int completed;
        public volatile int failed;
        public volatile String finishedAt;
        public volatile long elapsedMs;
        public volatile String error;
        public final List<StrategyResult> results =
            Collections.synchronizedList(new ArrayList<>());

        Job(String id, List<String> strategies, String start, String end,
            double capital, String submittedAt, BacktestRunService.PinnedProfile pinned) {
            this.id = id;
            this.strategies = strategies;
            this.start = start;
            this.end = end;
            this.capital = capital;
            this.submittedAt = submittedAt;
            this.pinnedProfile = pinned;
            this.profileId = pinned == null ? null : pinned.profile().id();
            this.profileFingerprint = pinned == null ? null : pinned.pin().fingerprint();
            this.profilePin = pinned == null ? null : immutableCopy(pinned.pin().toJson());
        }

        private static Map<String, Object> immutableCopy(Map<String, Object> src) {
            var out = new LinkedHashMap<String, Object>();
            for (var e : src.entrySet()) out.put(e.getKey(), immutableCopyValue(e.getValue()));
            return Collections.unmodifiableMap(out);
        }

        private static Object immutableCopyValue(Object v) {
            if (v instanceof Map<?, ?> m) {
                var out = new LinkedHashMap<String, Object>();
                for (var e : m.entrySet()) out.put(String.valueOf(e.getKey()),
                    immutableCopyValue(e.getValue()));
                return Collections.unmodifiableMap(out);
            }
            if (v instanceof Iterable<?> it) {
                var list = new ArrayList<Object>();
                for (Object o : it) list.add(immutableCopyValue(o));
                return Collections.unmodifiableList(list);
            }
            return v;
        }

        private static Object mutableCopyValue(Object v) {
            if (v instanceof Map<?, ?> m) {
                var out = new LinkedHashMap<String, Object>();
                for (var e : m.entrySet()) out.put(String.valueOf(e.getKey()),
                    mutableCopyValue(e.getValue()));
                return out;
            }
            if (v instanceof Iterable<?> it) {
                var list = new ArrayList<Object>();
                for (Object o : it) list.add(mutableCopyValue(o));
                return list;
            }
            return v;
        }

        void fail(String message) {
            this.error = message;
            this.status = "failed";
            this.finishedAt = Instant.now().toString();
        }

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("id", id);
            m.put("strategies", strategies);
            m.put("start", start);
            m.put("end", end);
            m.put("capital", capital);
            m.put("status", status);
            m.put("phase", phase);
            m.put("currentStrategy", currentStrategy);
            m.put("currentDate", currentDate);
            m.put("panelEnabled", panelEnabled);
            m.put("scoringDates", scoringDates);
            m.put("panelDone", panelDone);
            m.put("panelMs", panelMs);
            m.put("completed", completed);
            m.put("failed", failed);
            m.put("submittedAt", submittedAt);
            m.put("finishedAt", finishedAt);
            m.put("elapsedMs", elapsedMs);
            m.put("error", error);
            m.put("profileId", profileId);
            m.put("profileFingerprint", profileFingerprint);
            m.put("profilePin", profilePin == null ? null : mutableCopyValue(profilePin));
            synchronized (results) {
                m.put("results", results.stream().map(StrategyResult::toJson).toList());
            }
            return m;
        }
    }
}
