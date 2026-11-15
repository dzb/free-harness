package com.jujin.harness.market.collector;

import com.jujin.harness.market.cache.AnnouncementsCache;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.store.FinDataStore;
import com.jujin.harness.market.store.KlineStore;

import com.jujin.harness.market.client.BaiduKLineClient;
import com.jujin.harness.market.client.CninfoClient;
import com.jujin.harness.market.client.FundamentalsClient;
import com.jujin.harness.market.client.HiThinkClient;
import com.jujin.harness.market.client.TencentKLineClient;
import com.jujin.harness.market.client.TencentRateLimiter;
import com.jujin.harness.market.client.TickFlowClient;
import com.jujin.harness.market.DataFeed;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.http.AgentHttpClient;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.service.DataService;
import com.jujin.harness.market.service.StockInfoEnricher;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
    /** 公告日期轻量查询不拉取指标，使用更短间隔；其他阶段仍使用 API_DELAY_MS。 */
    private static final long PUBLISH_DATE_DELAY_MS = 50;
    private static final int PUBLISH_DATE_CONCURRENCY = 4;
    /** 因子引擎需要至少 120 根日 K（用于 MOMENTUM/PRICE52W）。 */
    private static final int MIN_DAILY_BARS_FOR_FACTORS = 120;
    private static final int MAX_CONSECUTIVE_ERRORS = 10;

    private final StockInfoIndex stockInfoIndex;
    private final StockInfoEnricher stockInfoEnricher;
    private final KlineStore klineStore;
    private final TickFlowClient tickFlow;
    private final BaiduKLineClient baiduKLineClient;
    private final TencentKLineClient tencentKLineClient;
    private final HiThinkClient hiThink;
    private final DataFeed dataFeed;
    private final NewsCache newsCache;
    private final FinDataStore finDataStore;
    private final FundamentalsClient fundamentalsClient;
    private final FundFlowCache fundFlowCache;
    private final AnnouncementsCache announcementsCache;
    private final CninfoClient cninfoClient;
    private final com.jujin.harness.market.http.AgentHttpClient httpRequester;
    private final AdjustmentFactorSyncService factorSyncService;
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
            TickFlowClient tickFlow,
            BaiduKLineClient baiduKLineClient,
            TencentKLineClient tencentKLineClient,
            HiThinkClient hiThink,
            DataFeed dataFeed,
            NewsCache newsCache,
            FinDataStore finDataStore,
            FundamentalsClient fundamentalsClient,
            FundFlowCache fundFlowCache,
            AnnouncementsCache announcementsCache,
            CninfoClient cninfoClient,
            com.jujin.harness.market.http.AgentHttpClient httpRequester,
            AdjustmentFactorSyncService factorSyncService) {
        this.stockInfoIndex = stockInfoIndex;
        this.stockInfoEnricher = stockInfoEnricher;
        this.klineStore = klineStore;
        this.tickFlow = tickFlow;
        this.baiduKLineClient = baiduKLineClient;
        this.tencentKLineClient = tencentKLineClient;
        this.hiThink = hiThink;
        this.dataFeed = dataFeed;
        this.newsCache = newsCache;
        this.finDataStore = finDataStore;
        this.fundamentalsClient = fundamentalsClient;
        this.fundFlowCache = fundFlowCache;
        this.announcementsCache = announcementsCache;
        this.cninfoClient = cninfoClient;
        this.httpRequester = httpRequester;
        this.factorSyncService = factorSyncService;
        this.progressFile = appDir.resolve("runtime/backfill/progress.json");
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

    /**
     * 续跑回填（启动自愈用）— **不重置 phase**，让持久化的 doneCodes 生效，
     * 跳过已完成的代码。与 {@link #backfill} 的区别仅在于不清 phase 状态。
     */
    public BackfillProgress resume(Set<String> phases, List<String> codes) {
        if (!running.compareAndSet(false, true)) {
            LOG.warn("Backfill already running — resume skipped");
            return loadProgress();
        }
        cancelled = false;
        this.sinceDate = null;
        try {
            return runBackfill(phases, codes, false);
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
        return runBackfill(phases, codes, true);
    }

    private BackfillProgress runBackfill(Set<String> phases, List<String> codes, boolean resetPhases) {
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
        // 新任务重置被请求的 phase（2026-11-15 修复）：旧实现里 phase 一旦 done 且
        // completed>=total，后续所有回补都被"already done/skipping"跳过——news 缓存
        // 因此永远停在 14 个文件。断点续跑语义保留在单次任务内（phase 内 skip 已补代码）。
        // resume 路径（resetPhases=false）跳过重置，让 doneCodes 续跑。
        if (resetPhases && phases != null) {
            for (String p : phases) {
                var ph = progress.phases.get(p);
                if (ph != null && !"pending".equals(ph.status)) {
                    ph.status = "pending";
                    ph.completed = 0;
                    ph.errors.clear();
                    ph.doneCodes.clear();
                }
            }
        }
        progress.sinceDate = null;   // 新任务视角（sinceDate 变更会再触发一次 reset，无害）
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
            // 深度重填：换 sinceDate 才清空重跑；同一 sinceDate 重启 = 断点续跑(保留 doneCodes)
            boolean sameTask = progress.sinceDate != null && progress.sinceDate.equals(sinceDate.toString());
            if (!"pending".equals(phase.status) && !sameTask) {
                phase.status = "pending";
                phase.completed = 0;
                phase.errors.clear();
                phase.doneCodes.clear();
                LOG.info("Phase [{}] reset to pending (sinceDate={} changed)", phaseName, sinceDate);
            } else if (!"pending".equals(phase.status)) {
                phase.status = "running";
                phase.completed = phase.doneCodes.size();
                LOG.info("Phase [{}] resuming {} done codes (same sinceDate={})",
                    phaseName, phase.doneCodes.size(), sinceDate);
            }
            progress.sinceDate = sinceDate.toString();
        } else if (!"pending".equals(phase.status)) {
            // 已完成但 completed < total → 上次运行不完整；doneCodes 存在则断点续跑（跳过已完成代码）
            if (phase.completed < phase.total) {
                if (!phase.doneCodes.isEmpty()) {
                    // 断点续跑 — 跳过已完成代码；completed 与 doneCodes 重新对齐
                    phase.completed = phase.doneCodes.size();
                    LOG.info("Phase [{}] was incomplete ({}/{}), resuming with {} done codes skipped",
                        phaseName, phase.completed, phase.total, phase.doneCodes.size());
                    phase.status = "running";
                } else {
                    LOG.info("Phase [{}] was incomplete ({}/{}), re-running", phaseName, phase.completed, phase.total);
                    phase.status = "pending";
                    phase.completed = 0;
                    phase.errors.clear();
                }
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
        if ("fundamentals".equals(phaseName)) {
            runPublishDatePhase(progress, phase, allCodes, runner, label);
            return;
        }
        phase.status = "running";
        phase.total = allCodes.size();
        saveProgress(progress);

        LOG.info("=== Phase: {} ({}) — {} stocks ===", label, phaseName, allCodes.size());
        int consecutiveErrors = 0;

        for (String code : allCodes) {
            if (cancelled) { phase.status = "cancelled"; saveProgress(progress); return; }
            if (phase.doneCodes.contains(code)) {
                continue; // 断点续跑 — 跳过已完成代码，completed 已在断点计数
            }
            try {
                runner.run(code);
                phase.completed++;
                phase.doneCodes.add(code);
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
            sleep("fundamentals".equals(phaseName) ? PUBLISH_DATE_DELAY_MS : API_DELAY_MS);
        }
        phase.status = cancelled ? "cancelled" : "done";
        saveProgress(progress);
        LOG.info("=== Phase {} done: {}/{} (errors: {}) ===",
            label, phase.completed, allCodes.size(), phase.errors.size());
    }

    /** 公告日期迁移只更新已有行，使用有限并发避免无意义地串行等待网络。 */
    private void runPublishDatePhase(BackfillProgress progress, PhaseProgress phase,
                                     List<String> allCodes, PhaseRunner runner, String label) {
        phase.status = "running";
        phase.total = allCodes.size();
        saveProgress(progress);
        var permits = new Semaphore(PUBLISH_DATE_CONCURRENCY);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<?>>();
            for (String code : allCodes) {
                if (phase.doneCodes.contains(code)) continue;
                futures.add(executor.submit(() -> {
                    if (cancelled) return;
                    try {
                        permits.acquire();
                        try {
                            runner.run(code);
                        } finally {
                            permits.release();
                        }
                        synchronized (phase) {
                            phase.completed++;
                            phase.doneCodes.add(code);
                            if (phase.completed % 100 == 0) {
                                saveProgress(progress);
                                LOG.info("  [{}] {}/{}", label, phase.completed, phase.total);
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (Exception e) {
                        synchronized (phase) {
                            phase.errors.add(code + ": " + e.getMessage());
                        }
                    }
                }));
            }
            for (var future : futures) {
                try { future.get(); }
                catch (InterruptedException ie) { Thread.currentThread().interrupt(); break; }
                catch (Exception e) { LOG.debug("Backfill worker failed: {}", e.toString()); }
            }
        }
        phase.status = cancelled ? "cancelled" : "done";
        saveProgress(progress);
        LOG.info("=== Phase {} done: {}/{} (errors: {}) ===",
            label, phase.completed, phase.total, phase.errors.size());
    }

    // ═══════════════════════════════════════════════════════════════
    // 各阶段实现
    // ═══════════════════════════════════════════════════════════════

    private void backfillStockInfo(String code) throws Exception {
        var identity = stockInfoIndex.getIdentity(code);
        if (identity == null) return;
        // 缓存命中但 conceptTags 为空 → 继续富化（2026-11-15 修复）：旧实现只看
        // 未过期就跳过，导致"有 industry 无标签"的历史条目永远不被补标签
        // （实测 stock_info.jsonl 641 行 0 行有 conceptTags → sectorHeatReady 恒 0）。
        var cached = stockInfoEnricher.peekCache(code);
        if (cached != null && cached.conceptTags() != null && !cached.conceptTags().isEmpty())
            return;
        stockInfoEnricher.enrich(identity);
    }

    /**
     * 该代码是否已有 QFQ 基准行 — 有则禁止写 raw(NONE) 数据，
     * 与 {@code DataCollector.fallbackToBaidu} 的混口径守卫保持一致：
     * QFQ 基准代码宁可留待腾讯源恢复，也不与 raw 拼接。
     */
    private boolean hasQfqBasis(String code) {
        return klineStore.hasAdjust(code, Market.CN, KlineStore.Period.DAILY, KlineStore.ADJUST_QFQ);
    }

    private void backfillKLineDaily(String code) throws Exception {
        // 定向回填时先清掉该代码的坏行，避免源端不返回某个坏日期时脏数据永久残留。
        boolean hadInvalidBars = klineStore.deleteInvalidBars(
            code, Market.CN, KlineStore.Period.DAILY) > 0;
        var latest = klineStore.latestDate(code, Market.CN, KlineStore.Period.DAILY);
        boolean needsDeepen = false;
        if (sinceDate != null) {
            var earliest = klineStore.earliestDate(code, Market.CN, KlineStore.Period.DAILY);
            var count = klineStore.recordCount(code, Market.CN, KlineStore.Period.DAILY);
            // 检查新鲜度 + K线深度（因子引擎需要 ≥120 根且覆盖到 sinceDate）
            boolean fresh = latest.isPresent() && !latest.get().isBefore(LocalDate.now().minusDays(1));
            boolean deep = earliest.isPresent() && !earliest.get().isAfter(sinceDate);
            if (!hadInvalidBars && fresh && deep && count >= MIN_DAILY_BARS_FOR_FACTORS) return;
            // 深度不足 → 需要深源。Sina 仅 500 根(~2年), 若先行写入会"假成功"
            // 短路掉更深的腾讯源 — 这正是全市场日线止步 2024-07 的根因。
            needsDeepen = !deep;
        } else {
            if (!hadInvalidBars && latest.isPresent()
                    && !latest.get().isBefore(LocalDate.now().minusDays(1))) return;
        }

        // 深度不足时腾讯优先(V2 主源: raw 至 2019-12 + 异步补复权因子)。
        // 非深源(Sina/TickFlow/适配器)只允许给已深代码保新鲜度 — 深度不足的
        // 股票若落浅源会"假完成"短路掉腾讯补深, 且腾讯熔断期批量走浅源会重复触发
        // 慢 MERGE。腾讯失败/熔断时依次走 hithink(同花顺官方, 10年深源)补深,
        // 两者都不可用时抛错 → 该码不入 doneCodes, 源恢复后由续跑补深。
        if (!needsDeepen && !hasQfqBasis(code) && trySinaKLine(code)) return;
        if (tryTencentKLine(code)) return;
        if (needsDeepen && tryHiThinkKLine(code)) return;
        if (needsDeepen) {
            throw new IllegalStateException(code + " deepen blocked: no deep source available"
                + (TencentKLineClient.isBlocked() ? " (Tencent rate-limited)" : " (Tencent down)"));
        }

        // TickFlow 备选 — raw 口径，QFQ 基准代码跳过
        if (!hasQfqBasis(code)) {
            try {
                String symbol = TickerNormalizer.toTickFlow(code, Market.CN);
                var bars = tickFlow.klines(symbol, 250);
                if (bars != null && !bars.isEmpty()) {
                    klineStore.upsert(bars, code, Market.CN, KlineStore.Period.DAILY);
                    return;
                }
            } catch (Exception e) {
                LOG.debug("TickFlow K-line failed for {}: {}", code, e.getMessage());
            }
        }

        // Sina 兜底(腾讯失败/熔断时保新鲜度) — 仅已深代码可达
        if (!hasQfqBasis(code) && trySinaKLine(code)) return;

        // 适配器链兜底
        dataFeed.fetch(DataTopic.KLINE_DAILY, code, Market.CN);
    }

    /**
     * hithink(同花顺官方) 深历史补写 — 腾讯 WAF/封禁时的 V2 替补主源。
     *
     * <p>官方不复权日 K(10 年窗口, 覆盖 2019-12→now) → 整段 replace 写 NONE,
     * 异步用官方 forward(前复权)/raw 比值补复权因子。与腾讯路径产物同构。
     */
    private boolean tryHiThinkKLine(String code) {
        if (!hiThink.enabled()) return false;
        try {
            var bars = hiThink.historical(code, DataCollector.KLINE_HISTORY_SINCE,
                LocalDate.now(), "none");
            if (bars == null || bars.isEmpty()) return false;
            var amounts = klineStore.amountMap(code, Market.CN, KlineStore.Period.DAILY);
            var merged = new ArrayList<KLineBar>(bars.size());
            for (var b : bars) {
                if (b.date() == null || b.open() == null || b.close() == null) continue;
                var amount = b.turnover() != null && b.turnover() > 0
                    ? BigDecimal.valueOf(b.turnover())
                    : BigDecimal.ZERO;
                var old = amounts.get(b.date());
                if (old != null && old.signum() > 0) amount = old;
                merged.add(new KlineStore.Bar(b.date(),
                    BigDecimal.valueOf(b.open()), BigDecimal.valueOf(b.high()),
                    BigDecimal.valueOf(b.low()), BigDecimal.valueOf(b.close()),
                    b.volume() != null ? b.volume().longValue() : 0L,
                    amount, KlineStore.ADJUST_NONE));
            }
            if (merged.isEmpty()) return false;
            if (klineStore.replace(merged, code, Market.CN, KlineStore.Period.DAILY,
                    KlineStore.ADJUST_NONE) == 0) {
                throw new IllegalStateException("hithink wrote 0 rows for " + code);
            }
            LOG.info("hithink deepened {}: {} raw bars", code, merged.size());
            if (factorSyncService != null) {
                List<KLineBar> rawForFactors = merged;
                Thread.ofVirtual().name("factor-sync-hithink-" + code).start(
                    () -> factorSyncService.syncFromHithinkRatio(code, rawForFactors));
            }
            return true;
        } catch (Exception e) {
            LOG.debug("hithink K-line deepen failed for {}: {}", code, e.getMessage());
            return false;
        }
    }

    /** Sina K 线 API — 历史深度 500 根，可覆盖到 2024 年中。 */
    private boolean trySinaKLine(String code) {
        try {
            String prefix = TickerNormalizer.marketPrefix(code);
            String url = "https://money.finance.sina.com.cn/quotes_service"
                + "/api/json_v2.php/CN_MarketData.getKLineData"
                + "?symbol=" + prefix + code + "&scale=240&ma=no&datalen=500";
            var req = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(url))
                .timeout(java.time.Duration.ofSeconds(15))
                .header("User-Agent", DataUtils.UA)
                .header("Referer", "https://finance.sina.com.cn/")
                .GET().build();
            var resp = httpRequester.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return false;
            var arr = com.jujin.freeway.commons.json.JsonUtils.parseArray(resp.body());
            if (arr == null || arr.isEmpty()) return false;

            var bars = new ArrayList<TickFlowClient.TickBar>();
            for (int i = 0; i < arr.size(); i++) {
                var row = arr.getObject(i);
                if (row == null) continue;
                String day = row.getString("day");
                if (day == null || day.length() < 10) continue;
                LocalDate date = LocalDate.parse(day.substring(0, 10));
                bars.add(new TickFlowClient.TickBar(date,
                    new java.math.BigDecimal(row.getString("open")),
                    new java.math.BigDecimal(row.getString("high")),
                    new java.math.BigDecimal(row.getString("low")),
                    new java.math.BigDecimal(row.getString("close")),
                    (long) Double.parseDouble(row.getString("volume"))));
            }
            if (!bars.isEmpty()) {
                klineStore.upsert(bars, code, Market.CN, KlineStore.Period.DAILY);
                return true;
            }
        } catch (Exception e) {
            LOG.debug("Sina K-line failed for {}: {}", code, e.getMessage());
        }
        return false;
    }

    /**
     * 腾讯 K 线 — 复用 {@link TencentKLineClient}（走 TencentRateLimiter 限流与熔断，
     * 与 DataCollector/DataService 同源同口径）。qfq 无成交额，写入前与存量 amount 合并。
     */
    private boolean tryTencentKLine(String code) {
        if (TencentKLineClient.isBlocked()) return false;
        try {
            // V2: 腾讯 day(raw) + 复权因子表（与 DataCollector 同源同口径）
            var bars = tencentKLineClient.fetchDay(code, DataCollector.KLINE_HISTORY_SINCE, LocalDate.now());
            if (bars == null || bars.isEmpty()) return false;
            var amounts = klineStore.amountMap(code, Market.CN, KlineStore.Period.DAILY);
            var merged = new ArrayList<com.jujin.harness.market.KLineBar>(bars.size());
            for (var b : bars) {
                var old = amounts.get(b.date());
                merged.add(old != null && old.signum() > 0
                    ? new KlineStore.Bar(b.date(), b.open(), b.high(), b.low(), b.close(), b.volume(),
                        old, b.adjust())
                    : b);
            }
            // 整股口径切换 + 整段重写 — 单事务（审计 F-23）；写 0 行视为失败，
            // 不得进 doneCodes（审计 6.1"假 done"：旧实现吞返回值，断点续跑永久跳过丢码）。
            var expected = merged.size();
            klineStore.transactional(() -> {
                if (klineStore.hasAdjust(code, Market.CN, KlineStore.Period.DAILY, KlineStore.ADJUST_QFQ)) {
                    for (var p : KlineStore.Period.values()) {
                        klineStore.deleteCode(code, Market.CN, p);
                    }
                }
                int written = klineStore.replace(merged, code, Market.CN,
                    KlineStore.Period.DAILY, KlineStore.ADJUST_NONE);
                if (written == 0) {
                    throw new IllegalStateException("0 rows written for " + code);
                }
            });
            if (factorSyncService != null) {
                List<KLineBar> rawForFactors = merged;
                Thread.ofVirtual().name("factor-sync-" + code).start(
                    () -> factorSyncService.syncFromRatioIfMissing(code, rawForFactors));
            }
            return true;
        } catch (Exception e) {
            LOG.debug("Tencent K-line failed for {}: {}", code, e.getMessage());
        }
        return false;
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
        // 周线直接从本地日线派生，不调外部 API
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
        // 月线直接从本地日线派生，不调外部 API
        derivePeriodFromDaily(code, KlineStore.Period.MONTHLY);
    }

    /** 从日线派生周线/月线（单一真源 = 日线，见 {@link PeriodKlineDeriver}）。覆盖该股全部日线历史。 */
    private void derivePeriodFromDaily(String code, KlineStore.Period period) throws Exception {
        var earliest = klineStore.earliestDate(code, Market.CN, KlineStore.Period.DAILY);
        if (earliest.isEmpty()) return;
        PeriodKlineDeriver.derive(klineStore, code, earliest.get(), LocalDate.now());
    }

    private void backfillFundamentals(String code) throws Exception {
        if (sinceDate != null) {
            var earliest = finDataStore.earliestDate(code);
            // 检查基本面深度：需要覆盖到 sinceDate 且至少有 2 年数据（YoY 增长需同比2期）
            if (earliest.isPresent() && !earliest.get().isAfter(sinceDate)) {
                var lines = finDataStore.queryHistory(code, LocalDate.now(), 90, 16);
                if (lines.size() >= 2) {
                    var years = new java.util.HashSet<String>();
                    for (String line : lines) {
                        try {
                            var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                            String ds = obj.getString("reportDate");
                            if (ds != null && ds.length() >= 4) years.add(ds.substring(0, 4));
                        } catch (Exception ignored) {}
                    }
                    if (years.size() >= 2) {
                        patchPublishDates(code);
                        if (finDataStore.missingPublishDateCount(code) == 0) return;
                    }
                }
            }
        } else {
            if (!finDataStore.query(code, LocalDate.now()).isBlank()) {
                patchPublishDates(code);
                if (finDataStore.missingPublishDateCount(code) == 0) return;
            }
        }
        dataFeed.collect(DataTopic.FINANCIALS, code, Market.CN);
    }

    private void patchPublishDates(String code) throws IOException, InterruptedException {
        var dates = fundamentalsClient.fetchPublishDates(code);
        if (!dates.isEmpty()) finDataStore.patchPublishDates(code, dates);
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
        // 只用本地价量推导，跳过 East Money push2（被墙）
        try {
            var bars = klineStore.query(code, Market.CN, KlineStore.Period.DAILY,
                LocalDate.now().minusDays(26), LocalDate.now());
            if (bars == null || bars.size() < 2) return;
            int n = bars.size();
            var last = bars.get(n - 1);
            var prev = bars.get(n - 2);
            double close = last.close().doubleValue();
            double prevClose = prev.close().doubleValue();
            if (prevClose <= 0) return;
            double chgPct = (close - prevClose) / prevClose;
            double avgVol = 0;
            int cnt = 0;
            for (int i = Math.max(0, n - 21); i < n - 1; i++) { avgVol += bars.get(i).volume(); cnt++; }
            avgVol = cnt > 0 ? avgVol / cnt : 1;
            double volRatio = avgVol > 0 ? last.volume() / avgVol : 1;
            String dir = Math.abs(chgPct) < 0.005 || volRatio < 1.3 ? "无明显信号"
                : chgPct > 0 ? "主力流入" : "主力流出";
            String text = String.format("个股资金流向（价量推导）:\n  股票: %s\n  主力方向: %s\n  涨跌: %.2f%% 量比: %.2f\n",
                code, dir, chgPct * 100, volRatio);
            fundFlowCache.append(code, text, LocalDate.now());
        } catch (Exception e) {
            LOG.debug("FundFlow derive failed for {}: {}", code, e.getMessage());
        }
    }

    private void backfillAnnouncements(String code) throws Exception {
        if (sinceDate != null) {
            var earliest = announcementsCache.earliestDate(code);
            if (earliest.isPresent() && !earliest.get().isAfter(sinceDate)) return;
        }
        try {
            var list = cninfoClient.fetch(code, 10);
            if (!list.isEmpty())
                announcementsCache.append(code, list, LocalDate.now());
        } catch (Exception e) {
            LOG.debug("Cninfo fetch failed for {}: {}", code, e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 进度持久化
    // ═══════════════════════════════════════════════════════════════

    private synchronized void saveProgress(BackfillProgress progress) {
        try {
            Files.createDirectories(progressFile.getParent());
            com.jujin.harness.market.AtomicWrite.write(progressFile, JsonUtils.toJson(progress.toJson()));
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
        /** 触发本轮的 sinceDate — 重启时与请求比较，区分"换口径重跑"与"同任务断点续跑"。 */
        public String sinceDate;
        public Map<String, PhaseProgress> phases = new LinkedHashMap<>();

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("status", status);
            m.put("startedAt", startedAt);
            m.put("completedAt", completedAt);
            if (sinceDate != null) m.put("sinceDate", sinceDate);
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
            p.sinceDate = obj.getString("sinceDate");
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
        /** 已完成代码集合 — 断点续跑时跳过，避免阶段内崩溃后整阶段重跑。 */
        public Set<String> doneCodes = new LinkedHashSet<>();

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("status", status);
            m.put("completed", completed);
            m.put("total", total);
            m.put("errors", List.copyOf(errors));
            m.put("doneCodes", List.copyOf(doneCodes));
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
            var doneArr = obj.getArray("doneCodes");
            if (doneArr != null) {
                for (int i = 0; i < doneArr.size(); i++) {
                    var c = doneArr.getString(i);
                    if (c != null) p.doneCodes.add(c);
                }
            }
            return p;
        }
    }

    @FunctionalInterface
    private interface PhaseRunner {
        void run(String code) throws Exception;
    }
}
