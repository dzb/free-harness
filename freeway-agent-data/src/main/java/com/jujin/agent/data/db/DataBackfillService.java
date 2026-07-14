package com.jujin.agent.data.db;

import com.jujin.agent.data.*;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * 全量A股数据预采集引擎 — 把 5534 只股票的诊股前置信息拉到本地缓存。
 *
 * <p>与现有 DataFeed/LocalDataStore 体系互补：负责批量预填缓存，
 * 诊股时 LocalDataStore 的 persistent cache 命中就不再走 live fetch。
 *
 * <h3>阶段</h3>
 * <ol>
 *   <li>{@code stock_info} — StockInfo 富化（行业/概念标签）</li>
 *   <li>{@code kline_daily} — K-line 日线</li>
 *   <li>{@code kline_weekly} — K-line 周线</li>
 *   <li>{@code kline_monthly} — K-line 月线</li>
 *   <li>{@code fundamentals} — 基本面数据</li>
 *   <li>{@code news} — 新闻数据</li>
 *   <li>{@code fundflow} — 资金流数据</li>
 *   <li>{@code announcements} — 公告数据</li>
 * </ol>
 */
public final class DataBackfillService {

    private static final Logger LOG = LoggerFactory.getLogger(DataBackfillService.class);

    private static final long API_DELAY_MS = 200;
    /** 因子引擎需要至少 120 根日 K（用于 MOMENTUM/PRICE52W）。 */
    private static final int MIN_DAILY_BARS_FOR_FACTORS = 120;
    private static final int MAX_CONSECUTIVE_ERRORS = 10;

    private final StockInfoIndex stockInfoIndex;
    private final StockInfoEnricher stockInfoEnricher;
    private final KlineStore klineStore;
    private final MootdxClient mootdxClient;
    private final BaiduKLineClient baiduKLineClient;
    private final DataFeed dataFeed;
    private final NewsCache newsCache;
    private final FundamentalsCache fundamentalsCache;
    private final FundFlowCache fundFlowCache;
    private final AnnouncementsCache announcementsCache;
    private final Path progressFile;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean cancelled;
    /** If non-null, re-check all stocks for coverage back to this date. */
    private volatile LocalDate sinceDate;

    @Inject
    public DataBackfillService(
            @Inject("appDir") Path appDir,
            StockInfoIndex stockInfoIndex,
            StockInfoEnricher stockInfoEnricher,
            KlineStore klineStore,
            MootdxClient mootdxClient,
            BaiduKLineClient baiduKLineClient,
            DataFeed dataFeed,
            NewsCache newsCache,
            FundamentalsCache fundamentalsCache,
            FundFlowCache fundFlowCache,
            AnnouncementsCache announcementsCache) {
        this.stockInfoIndex = stockInfoIndex;
        this.stockInfoEnricher = stockInfoEnricher;
        this.klineStore = klineStore;
        this.mootdxClient = mootdxClient;
        this.baiduKLineClient = baiduKLineClient;
        this.dataFeed = dataFeed;
        this.newsCache = newsCache;
        this.fundamentalsCache = fundamentalsCache;
        this.fundFlowCache = fundFlowCache;
        this.announcementsCache = announcementsCache;
        this.progressFile = appDir.resolve("diagnosis/backfill/progress.json");
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    public boolean isRunning() { return running.get(); }
    public void cancel() { cancelled = true; }

    /**
     * 启动回填。
     *
     * @param phases   要运行的阶段列表。null 或空表示全部。
     * @param codes    限定股票列表。null 或空表示全部 CN 股票。
     * @param sinceDate 如果非 null，检查数据覆盖范围是否回退至此日期，
     *                  已有足够数据则跳过。同时重置进度状态使阶段重新运行。
     */
    public BackfillProgress backfill(Set<String> phases, List<String> codes, LocalDate sinceDate) {
        if (!running.compareAndSet(false, true)) {
            LOG.warn("Backfill already running");
            return loadProgress();
        }
        cancelled = false;
        this.sinceDate = sinceDate;
        try {
            return runBackfill(phases, codes);
        } finally {
            this.sinceDate = null;
            running.set(false);
        }
    }

    /** 向后兼容 — 不带 sinceDate。 */
    public BackfillProgress backfill(Set<String> phases, List<String> codes) {
        return backfill(phases, codes, null);
    }

    /** 读取当前进度（不启动采集）。 */
    public BackfillProgress loadProgress() {
        if (!Files.exists(progressFile)) return new BackfillProgress();
        try {
            return BackfillProgress.fromJson(JsonUtils.parseObject(Files.readString(progressFile)));
        } catch (Exception e) {
            LOG.warn("Failed to load backfill progress: {}", e.getMessage());
            return new BackfillProgress();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部 — 执行引擎
    // ═══════════════════════════════════════════════════════════════

    private BackfillProgress runBackfill(Set<String> phases, List<String> codes) {
        stockInfoIndex.ensureLoaded();
        var allCodes = (codes != null && !codes.isEmpty())
            ? codes
            : stockInfoIndex.allCnCodes();

        if (allCodes.isEmpty()) {
            LOG.warn("No CN stocks found to backfill");
            return new BackfillProgress();
        }

        LOG.info("Backfill started for {} stocks, phases: {}",
            allCodes.size(), phases != null ? phases : "all");

        var progress = loadProgress();
        progress.status = "running";
        progress.startedAt = Instant.now().toString();

        runPhaseIfRequested(phases, progress, "stock_info", allCodes, this::backfillStockInfo, "行业/概念富化");
        runPhaseIfRequested(phases, progress, "kline_daily", allCodes, this::backfillKLineDaily, "K线日线");
        runPhaseIfRequested(phases, progress, "kline_weekly", allCodes, this::backfillKLineWeekly, "K线周线");
        runPhaseIfRequested(phases, progress, "kline_monthly", allCodes, this::backfillKLineMonthly, "K线月线");
        runPhaseIfRequested(phases, progress, "fundamentals", allCodes, this::backfillFundamentals, "基本面");
        runPhaseIfRequested(phases, progress, "news", allCodes, this::backfillNews, "新闻");
        runPhaseIfRequested(phases, progress, "fundflow", allCodes, this::backfillFundFlow, "资金流");
        runPhaseIfRequested(phases, progress, "announcements", allCodes, this::backfillAnnouncements, "公告");

        progress.status = cancelled ? "cancelled" : "completed";
        progress.completedAt = Instant.now().toString();
        saveProgress(progress);
        LOG.info("Backfill completed. {} phases done.", progress.phases.size());
        return progress;
    }

    private void runPhaseIfRequested(Set<String> phases, BackfillProgress progress,
                                     String phaseName, List<String> allCodes,
                                     PhaseRunner runner, String label) {
        if (cancelled) return;
        if (phases != null && !phases.isEmpty() && !phases.contains(phaseName)) return;

        var phase = progress.phases.computeIfAbsent(phaseName, k -> new PhaseProgress());
        // 总是更新 total 为当前宇宙大小，避免因进度文件残留旧 total 导致显示偏差
        phase.total = allCodes.size();

        if (sinceDate != null) {
            // 重置已完成阶段，让 runner 用 sinceDate 检查每只股的覆盖范围
            if (!"pending".equals(phase.status)) {
                phase.status = "pending";
                phase.completed = 0;
                phase.errors.clear();
                LOG.info("Phase [{}] reset to pending (sinceDate={})", phaseName, sinceDate);
            }
        } else if (!"pending".equals(phase.status)) {
            // 已完成但 completed < total → 说明上次运行不完整，自动重做
            if (phase.completed < phase.total) {
                LOG.info("Phase [{}] was incomplete ({}/{}), re-running", phaseName, phase.completed, phase.total);
                phase.status = "pending";
                phase.completed = 0;
                phase.errors.clear();
            } else {
                LOG.info("Phase [{}] already done/skipped (status={}, {}/{}), skipping",
                    phaseName, phase.status, phase.completed, phase.total);
                return;
            }
        }
        runPhase(progress, phaseName, phase, allCodes, runner, label);
    }

    private void runPhase(BackfillProgress progress, String phaseName,
                          PhaseProgress phase, List<String> allCodes,
                          PhaseRunner runner, String label) {
        phase.status = "running";
        phase.total = allCodes.size();
        saveProgress(progress);

        LOG.info("=== Phase: {} ({}) — {} stocks ===", label, phaseName, allCodes.size());
        int consecutiveErrors = 0;

        for (String code : allCodes) {
            if (cancelled) { phase.status = "cancelled"; saveProgress(progress); return; }
            try {
                runner.run(code);
                phase.completed++;
                consecutiveErrors = 0;
            } catch (Exception e) {
                String err = code + ": " + e.getMessage();
                phase.errors.add(err);
                consecutiveErrors++;
                LOG.warn("Backfill [{}] failed for {}: {} (consecutive: {})",
                    phaseName, code, e.getMessage(), consecutiveErrors);
                if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    LOG.error("Too many consecutive errors, stopping phase [{}]", phaseName);
                    break;
                }
            }
            if (phase.completed % 100 == 0) {
                saveProgress(progress);
                LOG.info("  [{}] {}/{}", label, phase.completed, allCodes.size());
            }
            sleep(API_DELAY_MS);
        }
        phase.status = cancelled ? "cancelled" : "done";
        saveProgress(progress);
        LOG.info("=== Phase {} done: {}/{} (errors: {}) ===",
            label, phase.completed, allCodes.size(), phase.errors.size());
    }

    // ═══════════════════════════════════════════════════════════════
    // 各阶段实现
    // ═══════════════════════════════════════════════════════════════

    private void backfillStockInfo(String code) throws Exception {
        var identity = stockInfoIndex.getIdentity(code);
        if (identity == null) return;
        if (stockInfoEnricher.peekCache(code) != null) return;
        stockInfoEnricher.enrich(identity);
    }

    private void backfillKLineDaily(String code) throws Exception {
        var latest = klineStore.latestDate(code, Market.CN, KlineStore.Period.DAILY);
        if (sinceDate != null) {
            var earliest = klineStore.earliestDate(code, Market.CN, KlineStore.Period.DAILY);
            var count = klineStore.recordCount(code, Market.CN, KlineStore.Period.DAILY);
            // 检查新鲜度 + K线深度（因子引擎需要 ≥120 根且覆盖到 sinceDate）
            boolean fresh = latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(1));
            boolean deep = earliest.isPresent() && !earliest.get().isAfter(sinceDate);
            if (fresh && deep && count >= MIN_DAILY_BARS_FOR_FACTORS) return;
        } else {
            if (latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(1))) return;
        }

        // 先试 Mootdx (TCP), 失败时用 Baidu (HTTP) 兜底
        boolean done = false;
        try {
            var bars = mootdxClient.kline(code, MootdxClient.Period.DAILY, 800);
            if (bars != null && !bars.isEmpty()) {
                klineStore.upsert(bars, code, Market.CN, KlineStore.Period.DAILY);
                done = true;
            }
        } catch (Exception e) {
            LOG.debug("Mootdx failed for {}, trying Baidu: {}", code, e.getMessage());
        }
        if (!done) {
            var bars = baiduKLineClient.fetch(code);
            if (bars != null && !bars.isEmpty())
                klineStore.upsert(bars, code, Market.CN, KlineStore.Period.DAILY);
        }
    }

    private void backfillKLineWeekly(String code) throws Exception {
        var latest = klineStore.latestDate(code, Market.CN, KlineStore.Period.WEEKLY);
        if (sinceDate != null) {
            var earliest = klineStore.earliestDate(code, Market.CN, KlineStore.Period.WEEKLY);
            if (latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(7))
                && earliest.isPresent() && !earliest.get().isAfter(sinceDate)) return;
        } else {
            if (latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(7))) return;
        }
        try {
            var bars = mootdxClient.kline(code, MootdxClient.Period.WEEKLY, 400);
            if (bars != null && !bars.isEmpty()) {
                klineStore.upsert(bars, code, Market.CN, KlineStore.Period.WEEKLY);
                return;
            }
        } catch (Exception ignored) {}
        // Baidu only supports daily kline, so weekly/monthly from daily
        derivePeriodFromDaily(code, KlineStore.Period.WEEKLY);
    }

    private void backfillKLineMonthly(String code) throws Exception {
        var latest = klineStore.latestDate(code, Market.CN, KlineStore.Period.MONTHLY);
        if (sinceDate != null) {
            var earliest = klineStore.earliestDate(code, Market.CN, KlineStore.Period.MONTHLY);
            if (latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(30))
                && earliest.isPresent() && !earliest.get().isAfter(sinceDate)) return;
        } else {
            if (latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(30))) return;
        }
        try {
            var bars = mootdxClient.kline(code, MootdxClient.Period.MONTHLY, 200);
            if (bars != null && !bars.isEmpty()) {
                klineStore.upsert(bars, code, Market.CN, KlineStore.Period.MONTHLY);
                return;
            }
        } catch (Exception ignored) {}
        derivePeriodFromDaily(code, KlineStore.Period.MONTHLY);
    }

    /** 从日线派生周线/月线（Baidu 只支持日线时的兜底）。 */
    private void derivePeriodFromDaily(String code, KlineStore.Period period) throws Exception {
        var daily = klineStore.query(code, Market.CN, KlineStore.Period.DAILY,
            LocalDate.now().minusDays(1000), LocalDate.now());
        if (daily == null || daily.size() < 20) return;
        if (period == KlineStore.Period.WEEKLY) {
            var w = com.jujin.agent.data.indicator.TechnicalSummary.computeWeekly(daily);
            if (w != null && !w.bars().isEmpty())
                klineStore.upsert(w.bars(), code, Market.CN, period);
        } else {
            var m = com.jujin.agent.data.indicator.TechnicalSummary.computeMonthly(daily);
            if (m != null && !m.bars().isEmpty())
                klineStore.upsert(m.bars(), code, Market.CN, period);
        }
    }

    private void backfillFundamentals(String code) throws Exception {
        if (sinceDate != null) {
            var earliest = fundamentalsCache.earliestDate(code);
            // 检查基本面深度：需要覆盖到 sinceDate 且至少有 2 年数据（YoY 增长需同比2期）
            if (earliest.isPresent() && !earliest.get().isAfter(sinceDate)) {
                var lines = fundamentalsCache.queryHistory(code, LocalDate.now(), 90, 16);
                if (lines.size() >= 2) {
                    var years = new java.util.HashSet<String>();
                    for (String line : lines) {
                        try {
                            var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                            String ds = obj.getString("reportDate");
                            if (ds != null && ds.length() >= 4) years.add(ds.substring(0, 4));
                        } catch (Exception ignored) {}
                    }
                    if (years.size() >= 2) return; // 有足够深度
                }
            }
        } else {
            if (!fundamentalsCache.query(code, LocalDate.now()).isBlank()) return;
        }
        dataFeed.collect(DataTopic.FINANCIALS, code, Market.CN);
    }

    private void backfillNews(String code) throws Exception {
        if (sinceDate != null) {
            var latest = newsCache.latestDate(code);
            var earliest = newsCache.earliestDate(code);
            if (latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(1))
                && earliest.isPresent() && !earliest.get().isAfter(sinceDate)) return;
        } else {
            var latest = newsCache.latestDate(code);
            if (latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(1))) return;
        }
        dataFeed.collect(DataTopic.NEWS, code, Market.CN);
    }

    private void backfillFundFlow(String code) throws Exception {
        if (sinceDate != null) {
            var earliest = fundFlowCache.earliestDate(code);
            if (earliest.isPresent() && !earliest.get().isAfter(sinceDate)) return;
        }
        dataFeed.collect(DataTopic.FUND_FLOW, code, Market.CN);
    }

    private void backfillAnnouncements(String code) throws Exception {
        if (sinceDate != null) {
            var earliest = announcementsCache.earliestDate(code);
            if (earliest.isPresent() && !earliest.get().isAfter(sinceDate)) return;
        }
        dataFeed.collect(DataTopic.POLICY, code, Market.CN);
    }

    // ═══════════════════════════════════════════════════════════════
    // 进度持久化
    // ═══════════════════════════════════════════════════════════════

    private synchronized void saveProgress(BackfillProgress progress) {
        try {
            Files.createDirectories(progressFile.getParent());
            Files.writeString(progressFile, JsonUtils.stringify(progress.toJson()));
        } catch (IOException e) {
            LOG.warn("Failed to save backfill progress: {}", e.getMessage());
        }
    }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据模型
    // ═══════════════════════════════════════════════════════════════

    /**
     * 整体进度 — 可变 POJO，手动 JSON 序列化/反序列化。
     */
    public static final class BackfillProgress {
        public String status = "idle";
        public String startedAt;
        public String completedAt;
        public Map<String, PhaseProgress> phases = new LinkedHashMap<>();

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("status", status);
            m.put("startedAt", startedAt);
            m.put("completedAt", completedAt);
            var pm = new LinkedHashMap<String, Object>();
            for (var e : phases.entrySet()) pm.put(e.getKey(), e.getValue().toJson());
            m.put("phases", pm);
            return m;
        }

        static BackfillProgress fromJson(JsonObject obj) {
            var p = new BackfillProgress();
            var s = obj.getString("status");
            p.status = s != null ? s : "idle";
            p.startedAt = obj.getString("startedAt");
            p.completedAt = obj.getString("completedAt");
            var phasesObj = obj.getObject("phases");
            if (phasesObj != null) {
                for (var key : phasesObj.keySet()) {
                    var v = phasesObj.getObject(key);
                    if (v != null) p.phases.put(key, PhaseProgress.fromJson(key, v));
                }
            }
            return p;
        }
    }

    /**
     * 单阶段进度 — 可变 POJO。
     */
    public static final class PhaseProgress {
        public String status = "pending";
        public int completed;
        public int total;
        public List<String> errors = new ArrayList<>();

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("status", status);
            m.put("completed", completed);
            m.put("total", total);
            m.put("errors", List.copyOf(errors));
            return m;
        }

        static PhaseProgress fromJson(String name, JsonObject obj) {
            var p = new PhaseProgress();
            var ps = obj.getString("status");
            p.status = ps != null ? ps : "pending";
            var pc = obj.getInt("completed");
            p.completed = pc != null ? pc : 0;
            var pt = obj.getInt("total");
            p.total = pt != null ? pt : 0;
            var errArr = obj.getArray("errors");
            if (errArr != null) {
                for (int i = 0; i < errArr.size(); i++)
                    p.errors.add(errArr.getString(i));
            }
            return p;
        }
    }

    @FunctionalInterface
    private interface PhaseRunner {
        void run(String code) throws Exception;
    }
}
