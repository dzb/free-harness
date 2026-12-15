package com.jujin.harness.app.backtest;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.backtest.guard.BacktestGuard;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.strategy.BatchFactorPipeline;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 因子面板预构建 — 异步、单飞，按交易日逐日 ensurePanel。
 *
 * <p>用于多策略回测/参数扫描前的预热；也支持手动把某段历史一次性算好。
 * 面板关闭时拒绝构建（否则每个日期都做无效批量装载）。
 */
public final class FactorPanelBuildService {

    private static final Logger LOG = LoggerFactory.getLogger(FactorPanelBuildService.class);

    private final BatchFactorPipeline pipeline;
    private final com.jujin.harness.factor.panel.CustomFactorPanelStore customPanels;
    private final AtomicReference<Job> current = new AtomicReference<>();

    /** 兼容旧测试/手动装配（无自定义面板统计）。 */
    public FactorPanelBuildService(BatchFactorPipeline pipeline) {
        this(pipeline, null);
    }

    @Inject
    public FactorPanelBuildService(BatchFactorPipeline pipeline,
            com.jujin.harness.factor.panel.CustomFactorPanelStore customPanels) {
        this.pipeline = pipeline;
        this.customPanels = customPanels;
    }

    public Job submit(LocalDate from, LocalDate to, int lag) {
        if (!pipeline.panelEnabled()) {
            throw new IllegalStateException("因子面板已被显式关闭（-Dfactor.panel.enabled=false）");
        }
        if (from == null || to == null || to.isBefore(from)) {
            throw new IllegalArgumentException("日期区间非法: " + from + " → " + to);
        }
        if (BacktestGuard.isRunning()) {
            throw new IllegalStateException("回测/面板构建已在运行中 — 请等待完成");
        }
        if (com.jujin.harness.app.ops.MaintenanceGuard.active()) {
            throw new IllegalStateException("系统维护中（"
                + com.jujin.harness.app.ops.MaintenanceGuard.reason() + "），请稍后重试");
        }
        var dates = tradingDays(from, to);
        if (dates.isEmpty()) throw new IllegalArgumentException("区间内没有交易日");
        var job = new Job("fp-" + UUID.randomUUID().toString().substring(0, 8),
            from, to, lag, dates.size(), Instant.now().toString());
        if (!current.compareAndSet(null, job)
                && !"completed".equals(current.get().status)
                && !"failed".equals(current.get().status)) {
            throw new IllegalStateException("已有面板构建任务在运行: " + current.get().id);
        }
        current.set(job);
        Thread.ofVirtual().name("factor-panel-build-" + job.id).start(() -> run(job, dates));
        return job;
    }

    public Job current() { return current.get(); }

    public Job get(String id) {
        var j = current.get();
        return j != null && j.id.equals(id) ? j : null;
    }

    private void run(Job job, List<LocalDate> dates) {
        if (BacktestGuard.isCollecting()) {
            LOG.info("FactorPanel build {} waiting for data collection to finish", job.id);
        }
        if (!BacktestGuard.beginAfterCollection(java.time.Duration.ofMinutes(30))) {
            job.fail("回测/采集占用超时 — 请重试");
            return;
        }
        try {
            long t0 = System.nanoTime();
            job.status = "running";
            pipeline.ensurePanels(dates, job.lag, d -> {
                job.currentDate = d.toString();
                job.done++;
            });
            job.elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            job.status = "completed";
            job.finishedAt = Instant.now().toString();
            LOG.info("FactorPanel build {} completed: {} dates in {}ms",
                job.id, dates.size(), job.elapsedMs);
        } catch (Exception e) {
            LOG.error("FactorPanel build {} failed: {}", job.id, e.getMessage(), e);
            job.fail(e.getMessage());
        } finally {
            BacktestGuard.end();
        }
    }

    /**
     * 手工失效：递增数据修订号，下一次读取立即走新目录（旧目录不再被引用，可手工删除）。
     *
     * <p>回测/面板构建运行中拒绝执行，避免同一轮回测跨两个修订目录。
     */
    public Map<String, Object> invalidate() {
        if (BacktestGuard.isRunning()) {
            throw new IllegalStateException("回测/面板构建运行中 — 请等待完成后再失效");
        }
        String previous = com.jujin.harness.kernel.FactorPanelRevision.current(
            com.jujin.harness.kernel.DataLayout.runtimeDir());
        String next = com.jujin.harness.kernel.FactorPanelRevision.bump(
            com.jujin.harness.kernel.DataLayout.runtimeDir());
        LOG.info("FactorPanel: revision {} → {} (admin invalidate)", previous, next);
        var out = new LinkedHashMap<String, Object>();
        out.put("previous", previous);
        out.put("revision", next);
        return out;
    }

    /** 当前版本/修订下的面板覆盖与占用（不触发构建）。 */
    public Map<String, Object> status(int lag) {
        var out = new LinkedHashMap<String, Object>();
        out.put("enabled", pipeline.panelEnabled());
        out.put("version", pipeline.panelVersion());
        out.put("revision", pipeline.panelRevision());
        out.put("maxBytes", Long.getLong("factor.panel.maxBytes", 5L * 1024 * 1024 * 1024));
        out.put("customPanels", customPanels != null ? customPanels.stats() : Map.of());
        out.put("lag", lag);
        Path dir = pipeline.panelRoot()
            .resolve(pipeline.panelVersion())
            .resolve("lag" + lag)
            .resolve(pipeline.panelRevision());
        out.put("dir", dir.toString());
        int files = 0;
        long bytes = 0;
        String first = null, last = null;
        if (Files.isDirectory(dir)) {
            try (var stream = Files.list(dir)) {
                for (Path p : stream.toList()) {
                    String n = p.getFileName().toString();
                    if (!n.endsWith(".jsonl.gz")) continue;
                    files++;
                    try { bytes += Files.size(p); } catch (Exception ignored) { /* best effort */ }
                    String d = n.substring(0, n.length() - ".jsonl.gz".length());
                    if (first == null || d.compareTo(first) < 0) first = d;
                    if (last == null || d.compareTo(last) > 0) last = d;
                }
            } catch (Exception e) {
                out.put("error", e.getMessage());
            }
        }
        out.put("files", files);
        out.put("bytes", bytes);
        out.put("firstDate", first);
        out.put("lastDate", last);
        var j = current.get();
        out.put("stats", com.jujin.harness.strategy.FactorPanelMetrics.snapshot());
        out.put("job", j != null ? j.toJson() : null);
        return out;
    }

    /** 交易日枚举（与 BacktestEngine 同口径：CN 日历 + 区间闭区间）。 */
    public static List<LocalDate> tradingDays(LocalDate from, LocalDate to) {
        var out = new ArrayList<LocalDate>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) out.add(d);
        }
        return out;
    }

    /** 异步构建任务状态。 */
    public static final class Job {
        public final String id;
        public final LocalDate from;
        public final LocalDate to;
        public final int lag;
        public final int total;
        public final String submittedAt;
        public volatile String status = "queued";
        public volatile int done;
        public volatile String currentDate;
        public volatile String finishedAt;
        public volatile long elapsedMs;
        public volatile String error;

        Job(String id, LocalDate from, LocalDate to, int lag, int total, String submittedAt) {
            this.id = id;
            this.from = from;
            this.to = to;
            this.lag = lag;
            this.total = total;
            this.submittedAt = submittedAt;
        }

        void fail(String message) {
            this.error = message;
            this.status = "failed";
            this.finishedAt = Instant.now().toString();
        }

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("id", id);
            m.put("from", from.toString());
            m.put("to", to.toString());
            m.put("lag", lag);
            m.put("status", status);
            m.put("done", done);
            m.put("total", total);
            m.put("currentDate", currentDate);
            m.put("submittedAt", submittedAt);
            m.put("finishedAt", finishedAt);
            m.put("elapsedMs", elapsedMs);
            m.put("error", error);
            return m;
        }
    }
}
