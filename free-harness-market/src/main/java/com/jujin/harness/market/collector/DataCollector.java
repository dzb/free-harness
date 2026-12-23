package com.jujin.harness.market.collector;

import com.jujin.harness.market.store.AdjustmentFactorStore;

import com.jujin.harness.market.notification.NotificationEvent;
import com.jujin.harness.market.notification.NotificationEvent.SourceDegraded;
import com.jujin.harness.market.client.BaiduKLineClient;
import com.jujin.harness.market.client.TencentKLineClient;
import com.jujin.harness.market.DataFeed;
import com.jujin.harness.market.DiagnosticContext;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.MetricEvent;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.freeway.ioc.event.EventBus;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Periodically collects K-line data via {@link DataFeed} (multi-source failover).
 * Incremental: only collects stocks whose latest stored bar is older than the cutoff.
 * Publishes progress events to EventBus when available.
 */
public final class DataCollector {

    private static final Logger LOG = LoggerFactory.getLogger(DataCollector.class);

    /**
     * CN 日线历史起点（地板）— 读 {@code collect.kline.earliest}（默认 2015-01-01）。
     *
     * <p>这里是<b>内部增量拉取的起点</b>（库内无数据时用到）；用户显式请求的起点早于
     * 地板由调用方明确拒绝（{@link com.jujin.harness.market.collect.CollectSettings#beforeFloor}），
     * 本方法不做静默钳制以外的决策。
     */
    public static LocalDate klineHistorySince() {
        return com.jujin.harness.market.collect.CollectSettings.klineEarliest();
    }

    /** 源恶化告警阈值：本轮留待恢复 ≥ 此数才通知（偶发单股失败不告警）。 */
    static final int SOURCE_ALERT_MIN_ATTEMPTED = 50;
    /** 源恶化告警去重窗口（限流冷却 600s 的 6 倍）。 */
    static final long SOURCE_ALERT_DEDUP_MS = 3_600_000L;
    /** 补采等待探活步长（catchUpLoop 每 30s 探一次腾讯是否恢复）。 */
    static final long CATCHUP_COOLDOWN_PROBE_MS = 30_000L;
    /**
     * CN 收盘切点（15:00）：交易日在此之前的"今天"日线尚未完成——
     * 第二锚点新鲜度阈值要回退到前一交易日（盘中半截 bar 收盘就会被覆盖，没有补的价值）。
     */
    static final java.time.LocalTime CN_MARKET_CLOSE = java.time.LocalTime.of(15, 0);
    /** 上次源恶化告警时间（1h 去重）。 */
    private volatile long lastSourceAlertAt;

    private final DataFeed dataFeed;
    private final KLineStore repo;
    private final TencentKLineClient tencentKLineClient;
    private final BaiduKLineClient baiduKLineClient;
    private final AccountStore accountStore;
    private final StockInfoIndex stockInfoIndex;
    private final EventBus eventBus;
    private final AdjustmentFactorSyncService factorSyncService;
    /** raw 入库服务（构造延迟到首次使用——需要 factorSyncService 就绪）。 */
    // 轮次 4 修复 #8：parallelCollect 8 并发线程进入——volatile+synchronized
    // 安全发布（此前 check-then-act 可双建且存在未安全发布）
    private volatile KLineIngestService ingestService;
    /** 第二锚点降级源（腾讯熔断时的 raw 增量补齐）；无状态，内部自带 1.5s 限速。 */
    private final com.jujin.harness.market.client.SinaKLineClient sinaKLineClient =
        new com.jujin.harness.market.client.SinaKLineClient();
    /** 新浪降级开关（-Dcollect.sinaFallback=false 关闭）。 */
    private static final boolean SINA_FALLBACK_ENABLED =
        com.jujin.harness.market.CalibrationSettings.bool("collect.sinaFallback", true);
    /** 降级观测：本轮新浪降级成功写入的股票数与拒绝数（resetRun 语义按轮清零）。 */
    private final java.util.concurrent.atomic.AtomicInteger sinaFallbackOk =
        new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger sinaFallbackRejected =
        new java.util.concurrent.atomic.AtomicInteger();

    /** 最近一轮降级统计（运维观测面：/api/data/freshness 附）。 */
    public java.util.Map<String, Object> lastFallbackStats() {
        return java.util.Map.of(
            "sinaFallbackOk", sinaFallbackOk.get(),
            "sinaFallbackRejected", sinaFallbackRejected.get(),
            "sinaFallbackEnabled", SINA_FALLBACK_ENABLED);
    }
    private static final int SINA_OVERLAP_DAYS = 40;

    public DataCollector(DataFeed dataFeed, KLineStore repo, TencentKLineClient tencentKLineClient,
                         BaiduKLineClient baiduKLineClient, AccountStore accountStore,
                         StockInfoIndex stockInfoIndex) {
        this(dataFeed, repo, tencentKLineClient, baiduKLineClient, accountStore, stockInfoIndex, null, null);
    }

    public DataCollector(DataFeed dataFeed, KLineStore repo, TencentKLineClient tencentKLineClient,
                         BaiduKLineClient baiduKLineClient, AccountStore accountStore,
                         StockInfoIndex stockInfoIndex, EventBus eventBus) {
        this(dataFeed, repo, tencentKLineClient, baiduKLineClient, accountStore, stockInfoIndex, eventBus, null);
    }

    /** 容器装配用（全依赖）。@Inject 显式标注：另有 6/7 参便利构造器，
     *  不能让框架的回退规则静默选中缺参数的版本（eventBus/factorSync 会为 null）。 */
    @com.jujin.freeway.ioc.annotation.Inject
    public DataCollector(DataFeed dataFeed, KLineStore repo, TencentKLineClient tencentKLineClient,
                         BaiduKLineClient baiduKLineClient, AccountStore accountStore,
                         StockInfoIndex stockInfoIndex, EventBus eventBus,
                         AdjustmentFactorSyncService factorSyncService) {
        this.dataFeed = Objects.requireNonNull(dataFeed, "dataFeed");
        this.repo = Objects.requireNonNull(repo, "repo");
        this.tencentKLineClient = Objects.requireNonNull(tencentKLineClient, "tencentKLineClient");
        this.baiduKLineClient = Objects.requireNonNull(baiduKLineClient, "baiduKLineClient");
        this.accountStore = Objects.requireNonNull(accountStore, "accountStore");
        this.stockInfoIndex = Objects.requireNonNull(stockInfoIndex, "stockInfoIndex");
        this.eventBus = eventBus;
        this.factorSyncService = factorSyncService;
    }

    /** "今日已跑过全市场 force 轮"标记文件 — 打断重启放大回路(封禁→重启→再 force→更深封禁)。 */
    private static final java.nio.file.Path FULL_PASS_FILE =
        com.jujin.harness.kernel.DataLayout.runtimeDir().resolve("data_full_pass.date");

    /** 纯谓词(可测): 上次 force 轮发生在今天或之后 → 自动路径跳过(手动 scope=all&force 不受限)。 */
    static boolean shouldSkipForcePass(java.time.LocalDate lastPass, java.time.LocalDate today) {
        return lastPass != null && !lastPass.isBefore(today);
    }

    public java.time.LocalDate lastForcePassDate() {
        try {
            if (!java.nio.file.Files.exists(FULL_PASS_FILE)) return null;
            String raw = java.nio.file.Files.readString(FULL_PASS_FILE).strip();
            return raw.isEmpty() ? null : java.time.LocalDate.parse(raw);
        } catch (Exception e) {
            return null;
        }
    }

    public void markForcePassDay() {
        try {
            java.nio.file.Files.createDirectories(FULL_PASS_FILE.getParent());
            java.nio.file.Files.writeString(FULL_PASS_FILE, TimeUtils.nowCn().toString());
        } catch (Exception ignored) { }
    }

    /**
     * 启动补采（2026-09 实机复盘）：15:30 的全市场采集依赖进程彼时存活 — 机器白天不开机
     * 数据会整周整周地落后（实测 3584 只停在 9-04）。warmup 自选采集完成后调用：全市场
     * 最新交易日落后最近 CN 交易日即后台补一轮增量（与 15:30 任务共享 single-flight，
     * 撞车静默跳过）。禁用：-Dfreeway.data.catchupOnStart=false。
     */
    public void catchUpAllMarketsIfStale() {
        var lastTd = TradingCalendar.adjustToLastTradingDay(TimeUtils.nowCn(), Market.CN);
        var latest = repo.maxTradeDate(Market.CN, KLineStore.Period.DAILY);
        int lagging = repo.staleCoverageCount(Market.CN, KLineStore.Period.DAILY, lastTd);
        if (!needsCatchUp(latest, lagging)) return;
        if (shouldSkipForcePass(lastForcePassDate(), TimeUtils.nowCn())) {
            LOG.info("Startup catch-up: {} codes lagging but force pass already ran today — "
                + "skip (manual POST /api/data/collect?scope=all&force=1 overrides)", lagging);
            return;
        }
        markForcePassDay();
        LOG.info("Startup catch-up: {} codes behind lastTd {} (max bar {}) — force-collect queued",
            lagging, lastTd, latest.map(Object::toString).orElse("(empty)"));
        Thread.ofVirtual().name("data-catchup").start(() -> catchUpLoop(lastTd));
    }

    /**
     * 补采重试环（实机 2026-09-19）：首轮常撞腾讯冷却期 — 已有 NONE 基准的码按防混锚
     * 设计不写 Baidu, 当轮 0 收。等熔断散场再试, 最多 3 轮、每轮冷却等待封顶 15 分钟。
     */
    void catchUpLoop(LocalDate lastTd) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            int n = 0;
            try {
                n = collectAllMarketsForce(true);   // 本环带等待重试：冷却即提前中止本轮
            } catch (Exception e) {
                LOG.warn("Startup catch-up attempt {} failed: {}", attempt, e.getMessage());
            }
            int still = repo.staleCoverageCount(Market.CN, KLineStore.Period.DAILY, lastTd);
            if (still == 0) {
                LOG.info("Startup catch-up done (attempt {}): lagging cleared, last round {} bars",
                    attempt, n);
                return;
            }
            // 判定口径 = unavailableNow()：全局熔断 **或** 三入口同时冷却都算限流
            // （2026-11-21 事故：只查 isBlocked() 会因"入口级冷却"被误判为非限流而放弃补采）
            if (!TencentKLineClient.unavailableNow()) {
                LOG.warn("Startup catch-up attempt {} left {} lagging (not rate-limit related) — stop",
                    attempt, still);
                return;
            }
            long waited = 0;
            while (TencentKLineClient.unavailableNow()
                    && waited < java.util.concurrent.TimeUnit.MINUTES.toMillis(15)) {
                try {
                    Thread.sleep(CATCHUP_COOLDOWN_PROBE_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                waited += CATCHUP_COOLDOWN_PROBE_MS;
            }
            LOG.info("Startup catch-up: cooldown cleared after {}ms, retrying (attempt {}/3)",
                waited, attempt + 1);
        }
    }

    /** 纯谓词（可测）: 空库, 或有代码落后于最近交易日 → 需补采。 */
    static boolean needsCatchUp(Optional<LocalDate> latest, int laggingCodes) {
        return latest.isEmpty() || laggingCodes > 0;
    }

    /** Collect K-line for all CN stocks — only fetches if stale（覆盖账本 lastTd 维度；
 *  agent 路由的 3 天新鲜度阈值在 DataAvailabilityRouter.KLINE_STALE_DAYS，两者语义不同）。 */
    public int collectAll() {
        var stocks = new java.util.HashSet<>(stockInfoIndex.allCnCodes());
        return collectIfStale(Market.CN, stocks, 3);
    }

    /** 全市场维护：A 股全量按陈旧度增量采集（港股/美股采集已随多市场支持移除）。 */
    public int collectAllMarkets() {
        return collectAll();
    }

    /**
     * 强制全市场补齐（收盘后手动补漏/修复用）：无视常规 3 天陈旧窗口，
     * 只跳过最新K线已到「CN 最近交易日」的股票（周末/节假日按官方交易日历回退，
     * 避免常规窗口把 09-02 这类差 1-2 天的代码判成 fresh 而永久漏采），
     * 其余一律按库内最新日期增量拉取至今日。
     */
    public int collectAllMarketsForce() {
        return collectAllMarketsForce(false);
    }

    /**
     * @param abortIfHostsCooling 启动补采环专用：三入口同时冷却时提前中止本轮（由调用方等待重试）。
     *     手动 {@code scope=all&force=1} 走 {@code false} —— 手动轮没有重试环，中止只会让
     *     用户白点一次，且它随后会 markForcePassDay() 把当天的自动补采一起挡掉。
     */
    int collectAllMarketsForce(boolean abortIfHostsCooling) {
        LocalDate lastTd = TradingCalendar.adjustToLastTradingDay(TimeUtils.nowCn(), Market.CN);
        LOG.info("Force collect-all: refresh CN codes whose latest bar < {} (last trading day)", lastTd);
        return forceRefreshIfNotAt(Market.CN, new java.util.HashSet<>(stockInfoIndex.allCnCodes()),
            lastTd, abortIfHostsCooling);
    }

    /**
     * force 采集主循环：latestDatesByCode(from=cutoff) 返回最新交易日 ≥ cutoff 的代码，
     * 出现在 map 中即视为已到最近交易日（跳过）；未出现者全部增量拉取。
     */
    private int forceRefreshIfNotAt(Market market, Set<String> stocks, LocalDate cutoff,
                                    boolean abortIfHostsCooling) {
        // force 全市场补齐时抑制因子 spawn（缺失因子读取侧 raw 兜底，让 K 线写库独占限流）
        forcePassSuppressesFactorSync = true;
        try {
            return runCollection(market, stocks, "data-collection-force",
                latest -> !latest.isBefore(cutoff),
                (bars, skipped, ms) -> LOG.info(
                    "Force collect: {} already-at-{}, {} bars from {} stocks, {}ms",
                    skipped, cutoff, bars, stocks.size(), ms),
                abortIfHostsCooling);
        } finally {
            forcePassSuppressesFactorSync = false;
        }
    }

    /** Collect K-line for watchlist only. */
    public int collectWatchlist() { return collectFromCodes(watchlist()); }

    /** 并行度上限 — 全市场采集并发数（网络+DB 压力有界）。 */
    private static final int PARALLELISM = 8;

    /**
     * single-flight 守卫：采集期间再次触发直接拒绝（返回 -1），
     * 避免启动 stale-collect 与手动 collect / 调度任务双重采集互相拖慢。
     * 并发场景下两次采集会共享受限流器 + 写锁，全部变慢且 HTTP 长阻塞。
     */
    private final java.util.concurrent.atomic.AtomicBoolean collecting =
        new java.util.concurrent.atomic.AtomicBoolean(false);

    /** force 全市场补齐期间抑制因子同步 spawn（K线写库优先，见 switchToRaw）。 */
    private volatile boolean forcePassSuppressesFactorSync = false;

    /** 是否正在采集中（供路由/日志展示）。 */
    public boolean isCollecting() { return collecting.get(); }

    /**
     * 限并发并行执行每个 code 的采集任务：虚拟线程 + 信号量。
     * 并发上限 {@value #PARALLELISM}，避免全市场几千只股票串行采集耗时过长。
     * 各数据源自身的限流器（mootdx）仍生效，天然二次节流。
     */
    private void parallelCollect(Set<String> stocks, java.util.function.Consumer<String> task) {
        var sem = new Semaphore(PARALLELISM);
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String code : stocks) {
                try {
                    sem.acquire();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                exec.submit(() -> {
                    try { task.accept(code); }
                    finally { sem.release(); }
                });
            }
        } // close() 等待所有任务完成
    }

    /** Collect K-line for a given set of stocks. Only fetches if stale (collectIncremental). */
    private int collectFromCodes(Set<String> stocks) {
        return runCollection(Market.CN, stocks, "data-collection", null,
            (bars, skipped, ms) -> LOG.info(
                "Collected {} K-line bars across {} stocks in {}ms", bars, stocks.size(), ms));
    }

    /**
     * 采集主循环模板 — 三段（force / codes / stale）此前各写一遍同一骨架
     * （2026-11-16 去重）：CAS 单飞 → DiagnosticContext 标记 → DataCollectStarted →
     * 覆盖账本查询 → parallelCollect + per-code 进度/失败事件 → 收尾 Done+Metric。
     *
     * <p>差异以参数表达：{@code task} 名、跳过谓词（stale/force 需判已新鲜）、
     * 收尾日志文案。两条不变量不变：CAS 失败返回 -1（调用方视为"忙"）；
     * 主线程与工作线程各 put/remove 一次 DiagnosticContext（归因不断链）。
     *
     * @param skipIfFresh 返回 true = 该代码已新鲜，跳过（计入 skipped）
     * @param logFinish   收尾日志（totalBars, skipped, durationMs）
     */
    private int runCollection(Market market, Set<String> stocks, String task,
                              java.util.function.Predicate<LocalDate> skipIfFresh,
                              FinishLog logFinish) {
        return runCollection(market, stocks, task, skipIfFresh, logFinish, false);
    }

    /**
     * 同上；{@code abortIfHostsCooling} = 全市场补采时，一旦三入口同时冷却就提前中止本轮
     * （再跑剩下的几千只只会全白撞：entry 判定会把每只都送去降级链/留待恢复）。
     */
    private int runCollection(Market market, Set<String> stocks, String task,
                              java.util.function.Predicate<LocalDate> skipIfFresh,
                              FinishLog logFinish, boolean abortIfHostsCooling) {
        if (!collecting.compareAndSet(false, true)) {
            LOG.warn("DataCollector: collection already in progress — skip concurrent trigger");
            return -1;
        }
        try {
            DiagnosticContext.put("task", task);
            try {
                long startTime = System.currentTimeMillis();
                if (eventBus != null) eventBus.publishEvent(new NotificationEvent.DataCollectStarted(stocks.size()));
                final Map<String, LocalDate> latestByCode;
                var cov = repo.coverageLastDates(market, KLineStore.Period.DAILY);
                latestByCode = cov != null ? cov
                    : repo.latestDatesByCode(market, KLineStore.Period.DAILY,
                        com.jujin.harness.market.TimeUtils.nowCn().minusYears(2));
                var total = new AtomicInteger();
                var i = new AtomicInteger();
                var skipped = new AtomicInteger();
                var aborted = new java.util.concurrent.atomic.AtomicBoolean(false);
                parallelCollect(stocks, code -> {
                    DiagnosticContext.put("task", task);
                    try {
                        // 回测优先：有回测在等采集结束 → 本轮提前让路（剩余留待下一轮）
                        if (com.jujin.harness.kernel.DbActivityGuard.isBacktestPending()) {
                            int done = i.incrementAndGet();
                            if (aborted.compareAndSet(false, true)) {
                                LOG.info("{}: 回测等待中，采集提前让路（剩余 {} 只留待下一轮）",
                                    task, Math.max(0, stocks.size() - done));
                            }
                            return;
                        }
                        if (abortIfHostsCooling && TencentKLineClient.allHostsCoolingDown()) {
                            // 本轮剩下的请求都会撞冷却：提前中止，交给 catchUpLoop 等待重试
                            int done = i.incrementAndGet();
                            if (aborted.compareAndSet(false, true)) {
                                LOG.info("{}: 三入口同时冷却，本轮中止，{}s 后重试（剩余 {} 只留待下一轮）",
                                    task, CATCHUP_COOLDOWN_PROBE_MS / 1000,
                                    Math.max(0, stocks.size() - done));
                            }
                            return;
                        }
                        var latest = latestByCode.get(code);
                        if (skipIfFresh != null && latest != null && skipIfFresh.test(latest)) {
                            skipped.incrementAndGet();
                            i.incrementAndGet();
                            return;
                        }
                        int n = collectIncremental(code);
                        total.addAndGet(n);
                        int seq = i.incrementAndGet();
                        if (eventBus != null) eventBus.publishEvent(
                            new NotificationEvent.DataCollectProgress(code, seq, stocks.size(), null));
                    } catch (Exception e) {
                        LOG.warn("Failed to collect K-line for {}", code, e);
                        if (eventBus != null) eventBus.publishEvent(new NotificationEvent.DataCollectFailed(
                            "采集 " + code + " 失败: " + e.getMessage()));
                    } finally {
                        DiagnosticContext.remove("task");
                    }
                });
                long durationMs = System.currentTimeMillis() - startTime;
                int totalBars = total.get();
                logFinish.log(totalBars, skipped.get(), durationMs);
                if (eventBus != null) {
                    eventBus.publishEvent(new NotificationEvent.DataCollectDone(totalBars, stocks.size()));
                    eventBus.publishEvent(new MetricEvent.DataCollectionComplete(stocks.size(), durationMs));
                }
                return totalBars;
            } finally {
                DiagnosticContext.remove("task");
            }
        } finally {
            collecting.set(false);
        }
    }

    /** 收尾日志回调（各路径文案不同）。 */
    @FunctionalInterface
    interface FinishLog { void log(int bars, int skipped, long durationMs); }

    /**
     * Collect K-line only for stocks whose latest bar is older than {@code maxAgeDays}.
     * Skips stocks that are already fresh, avoiding mootdx TCP connections for them.
     */
    public int collectIfStale(Set<String> stocks, int maxAgeDays) {
        return collectIfStale(Market.CN, stocks, maxAgeDays);
    }

    /** CN 自选股陈旧度采集（warmup 快速路径）。 */
    public int collectIfStale(int maxAgeDays) {
        return collectIfStale(watchlist(), maxAgeDays);
    }

    /** Collect K-line only for stocks whose latest bar is older than maxAgeDays. */
    public int collectIfStale(Market market, Set<String> stocks, int maxAgeDays) {
        try {
            long startTime = System.currentTimeMillis();
            LocalDate cutoff = com.jujin.harness.market.TimeUtils.nowCn().minusDays(maxAgeDays);
            sinaFallbackOk.set(0);
            sinaFallbackRejected.set(0);
            return runCollection(market, stocks, "data-collection-stale",
                latest -> latest.isAfter(cutoff),
                (bars, skipped, ms) -> {
                    LOG.info("Stale collect: {} fresh/skipped, {} bars from {} stocks, {}ms"
                            + " (sinaFallback: {} ok / {} rejected)",
                        skipped, bars, stocks.size(), ms,
                        sinaFallbackOk.get(), sinaFallbackRejected.get());
                    // 源恶化告警：主源熔断 + 本轮大量留待恢复 → 发布事件（1h 去重），
                    // webhook 发送由 app 层 EventStreamModule 统一映射（S3-1：market 只发布）
                    int attempted = stocks.size() - skipped;
                    if (eventBus != null && TencentKLineClient.unavailableNow()
                            && attempted >= SOURCE_ALERT_MIN_ATTEMPTED
                            && System.currentTimeMillis() - lastSourceAlertAt > SOURCE_ALERT_DEDUP_MS) {
                        lastSourceAlertAt = System.currentTimeMillis();
                        eventBus.publishEvent(new SourceDegraded("腾讯", "主源熔断，本轮 " + attempted
                            + " 只留待源恢复，日线增量停滞。源恢复后采集将自动补齐，无需人工干预。"));
                        LOG.warn("源恶化告警已发布（attempted={} bars={})", attempted, bars);
                    }
                });
        } catch (Exception e) {
            // 兼容原签名（无 throws）——模板内部已 best-effort，此处兜底
            LOG.warn("Stale collect failed: {}", e.getMessage());
            return 0;
        }
    }

    /**
     * Fetch and store K-line for a single stock.
     *
     * <p>窗口与写入契约（CN 日线）：首选 {@link TencentKLineClient} 前复权（qfq）全量直写，
     * 口径 QFQ；qfq 无成交额，写入前与存量 amount 合并保留。随后增量派生周/月线。
     * 腾讯被风控/无数据时，对无腾讯 QFQ 基准的代码回退 {@link BaiduKLineClient}（同为前复权，
     * 统一标记 QFQ），保证数据连续（腾讯 QFQ 基准代码宁可留待源恢复，避免混锚点）。
     */
    int collectIncremental(String code) throws IOException {
        // 只清理该代码的坏历史行；不需要为少数脏代码重采全市场。
        repo.deleteInvalidBars(code, Market.CN, KLineStore.Period.DAILY);
        // 此刻不该打腾讯（全局熔断 或 三入口同时冷却）→ 第二锚点（新浪 raw + 重叠校验）优先，
        // 未写成功再走 Baidu（无基准代码），两者皆弃 → 留待主源恢复
        if (TencentKLineClient.unavailableNow()) {
            int n = sinaAttempt(code);
            if (n > 0) return n;
            return fallbackToBaidu(code);
        }
        // V2: 腾讯 day(raw) 写入 + 复权因子表，本地计算复权价（口径自控）
        // 增量起点 = 库内最新交易日（无数据时回退全量起点），避免每次全量重拉。
        // 存量 QFQ（V2 切换未完成）代码例外：switchToRaw 会整删三周期再回写本次
        // 窗口，若仍用增量窗口会把历史截断到最近 ~640 根 — 必须先全史回填再切换。
        boolean legacyQfqBasis = repo.hasAdjust(code, Market.CN,
            KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
        LocalDate floor = klineHistorySince();
        LocalDate fetchFrom = legacyQfqBasis
            ? floor
            : repo.latestDate(code, Market.CN, KLineStore.Period.DAILY)
                .map(d -> d.minusDays(10))   // 冗余窗口，覆盖可能的停牌/补录
                .orElse(floor);
        if (fetchFrom.isBefore(floor)) fetchFrom = floor;
        List<KLineBar> bars;
        try {
            bars = tencentKLineClient.fetchDay(code, fetchFrom, TimeUtils.nowCn());
        } catch (com.jujin.harness.market.client.TencentHostsCoolingDownException e) {
            // 上面的判定之后三入口才同时冷却（竞态）：与全局熔断同语义 → 接第二锚点，
            // 不当成采集失败（失败会把整只股票记 WARN 并继续白撞）
            LOG.debug("Tencent hosts cooling down for {} — 转第二锚点: {}", code, e.getMessage());
            int n = sinaAttempt(code);
            if (n > 0) return n;
            return fallbackToBaidu(code);
        }
        if (bars == null || bars.isEmpty()) {
            // 本地未判熔断但腾讯返回空（服务器侧拒绝/风控放行后仍不可用）——同样接第二锚点
            int n = sinaAttempt(code);
            if (n > 0) return n;
            return fallbackToBaidu(code);
        }
        var amounts = repo.amountMap(code, Market.CN, KLineStore.Period.DAILY);
        var merged = mergeAmounts(bars, amounts);
        int n = switchToRaw(code, merged);
        PeriodKLineDeriver.derive(repo, code,
            TimeUtils.nowCn().minusDays(PeriodKLineDeriver.INCREMENTAL_WINDOW_DAYS), TimeUtils.nowCn());
        return n;
    }

    /**
     * 第二锚点降级（2026-11-15）：腾讯熔断时用新浪 raw 增量补齐**有基准**的代码。
     *
     * <p>锚点安全性：raw 价格是市场成交真值（与源无关），factor 表独立维护——
     * 新浪 bars 经 {@link AnchorValidator} 重叠区校验（OHLC 0.1% + 量纲）通过才写
     * NONE 口径，锚点链不破坏。校验不过/无数据 → 0（继续 Baidu/留待主源）。
     * 属性 -Dcollect.sinaFallback=false 关闭。
     */
    /**
     * 新浪第二锚点尝试（开关集中在此——unavailableNow 与腾讯空返回两条路径共用）。
     * 已到最近收盘交易日的股票直接跳过——账本滞后会把 fresh 股误送进降级链，
     * 不加此守卫整轮会被 1.5s 限速拖长 50 倍。
     */
    private int sinaAttempt(String code) {
        if (!SINA_FALLBACK_ENABLED) return 0;
        var latest = repo.latestDate(code, Market.CN, KLineStore.Period.DAILY);
        // 判据 = "是否已到最近**已收盘**交易日"，不再是"3 天窗口"：
        // 2026-11-21 事故里缺 11-20 的 1618 只最新日期就是 11-19（3 天内），
        // 旧判据把它们一律判 fresh → 腾讯一挂就永远不走新浪兜底。
        // 盘中（<15:00）阈值回退到前一交易日：今天这根日线还没走完，不算"该补"。
        LocalDate lastClosedTd = lastClosedTradingDay(TimeUtils.nowCnDateTime(), Market.CN);
        if (sinaFallbackFresh(latest, lastClosedTd)) return 0;
        return fallbackToSinaRaw(code);
    }

    /**
     * 纯函数（可测）：最近**已收盘**交易日。
     *
     * <p>交易日且 CN 时间早于收盘切点（{@link #CN_MARKET_CLOSE}，15:00）→ 回退到前一交易日
     * （今天的日线尚未完成）；收盘后、或非交易日 → 即
     * {@link TradingCalendar#adjustToLastTradingDay} 的结果。
     *
     * <p>时间由调用方以 CN 时区传入（{@code TimeUtils.nowCnDateTime()}），本函数不读系统时钟，
     * 边界（14:59 / 15:01）可直接单测。
     */
    static LocalDate lastClosedTradingDay(java.time.LocalDateTime nowCn, Market market) {
        if (nowCn == null) return null;
        LocalDate day = nowCn.toLocalDate();
        LocalDate lastTd = TradingCalendar.adjustToLastTradingDay(day, market);
        if (lastTd != null && lastTd.equals(day) && nowCn.toLocalTime().isBefore(CN_MARKET_CLOSE)) {
            return TradingCalendar.adjustToLastTradingDay(day.minusDays(1), market);
        }
        return lastTd;
    }

    /**
     * 纯谓词（可测）：库内最新日线不早于最近已收盘交易日 → 视为 fresh，跳过第二锚点。
     *
     * <p>守卫保留（否则整轮被新浪 1.5s 限速拖长）；早于最近已收盘交易日一天即允许降级补齐。
     */
    static boolean sinaFallbackFresh(Optional<LocalDate> latest, LocalDate lastClosedTradingDay) {
        return latest != null && latest.isPresent() && lastClosedTradingDay != null
            && !latest.get().isBefore(lastClosedTradingDay);
    }

    private int fallbackToSinaRaw(String code) {
        try {
            var latest = repo.latestDate(code, Market.CN, KLineStore.Period.DAILY);
            if (latest.isEmpty()) return 0;   // 无基准 → Baidu 老路径
            var from = latest.get().minusDays(SINA_OVERLAP_DAYS);
            var dbOverlap = repo.query(code, Market.CN, KLineStore.Period.DAILY, from, latest.get());
            var bars = sinaKLineClient.fetchDay(code, from, TimeUtils.nowCn());
            if (bars == null || bars.isEmpty()) {
                LOG.warn("Sina raw fallback {}: 无数据（网关空响应/解析失败）", code);
                return 0;
            }
            // 第二锚点专用：库内最后一天可能是盘中快照，允许「尾日放宽」（回填窗口不走这里）
            var verdict = AnchorValidator.validateAllowIntradayTail(dbOverlap, bars);
            if (!verdict.ok()) {
                sinaFallbackRejected.incrementAndGet();
                LOG.warn("Sina raw fallback {}: 锚点校验不过（{}）— 留待主源恢复", code, verdict.reason());
                return 0;
            }
            var fresh = new java.util.ArrayList<>(bars.stream()
                .filter(b -> b.date().isAfter(latest.get())).toList());
            boolean intradayTail =
                verdict.reason().equals(AnchorValidator.OK_INTRADAY_TAIL_PREFIX + latest.get());
            if (intradayTail) {
                // 尾日是盘中快照（校验已确认仅尾日不一致）→ 用新浪收盘值覆盖修正它，
                // 否则该股尾日那根永远是盘中价（后续增量从尾日+1 起，不会自己修好）
                bars.stream().filter(b -> b.date().equals(latest.get())).findFirst()
                    .ifPresent(fresh::add);
            }
            if (fresh.isEmpty()) return 0;
            var amounts = repo.amountMap(code, Market.CN, KLineStore.Period.DAILY);
            // 快照成交额同样是半截值：宁可缺（0），也不要让它挂到修正后的收盘行上
            if (intradayTail) amounts.remove(latest.get());
            var merged = mergeAmounts(fresh, amounts);
            int n = repo.upsert(merged, code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE);
            PeriodKLineDeriver.derive(repo, code,
                TimeUtils.nowCn().minusDays(PeriodKLineDeriver.INCREMENTAL_WINDOW_DAYS), TimeUtils.nowCn());
            sinaFallbackOk.incrementAndGet();
            LOG.info("Sina raw fallback: {} {} 根 (NONE, 重叠 {} 天校验通过 {})",
                code, n, verdict.overlapDays(), verdict.reason());
            return n;
        } catch (Exception e) {
            LOG.warn("Sina raw fallback failed for {}: {}", code, e.toString());
            return 0;
        }
    }

    /**
     * 腾讯 qfq 不可用时的备用源回退：对无腾讯 QFQ 基准的代码写 Baidu 前复权，
     * 统一标记 QFQ（实测 Baidu getstockquotation 返回即前复权，与腾讯口径一致）。
     * 腾讯恢复后由下次 qfq 全量覆盖；对腾讯 QFQ 基准代码跳过，避免临时混锚点。
     */
    private int fallbackToBaidu(String code) {
        try {
            // V2: 已切 raw（NONE）的股票同样留待腾讯恢复 — Baidu 前复权写入会与 raw 混口径
            if (repo.hasAdjust(code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ)
                    || repo.hasAdjust(code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_NONE)) {
                LOG.warn("Tencent unavailable for {} (existing basis) — 留待源恢复", code);
                return 0;
            }
            var bars = baiduKLineClient.fetch(code);
            if (bars == null || bars.isEmpty()) return 0;
            int n = repo.upsert(bars, code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
            PeriodKLineDeriver.derive(repo, code,
                TimeUtils.nowCn().minusDays(PeriodKLineDeriver.INCREMENTAL_WINDOW_DAYS), TimeUtils.nowCn());
            LOG.info("Tencent qfq unavailable for {} — 回退 Baidu {} 根 (QFQ)", code, n);
            return n;
        } catch (Exception e) {
            LOG.debug("Baidu fallback failed for {}: {}", code, e.getMessage());
            return 0;
        }
    }

    /** 腾讯 qfq 无成交额 — 用存量 amount 补齐（同日期），新日期 amount=0。 */
    private static List<KLineBar> mergeAmounts(List<? extends KLineBar> bars,
                                               java.util.Map<LocalDate, BigDecimal> amounts) {
        var out = new ArrayList<KLineBar>(bars.size());
        for (var b : bars) {
            var old = amounts.get(b.date());
            if (old != null && old.signum() > 0) {
                out.add(new KLineStore.Bar(b.date(), b.open(), b.high(), b.low(), b.close(), b.volume(),
                    old, b.adjust()));
            } else {
                out.add(b);
            }
        }
        return out;
    }

    /**
     * V2 raw 写入 + 整股口径切换。
     *
     * <p>口径是表级属性：存量 QFQ（腾讯 qfq 历史）切 raw 时，先用存量 qfq 与
     * 新拉 raw 的比值生成每日因子（factor = qfq/raw，标准算法，零额外请求），
     * 再删三周期旧行（防混口径），raw 全量写入后全量重派生周/月。
     * 新股票（无存量）由因子同步服务异步拉 qfq+raw 生成因子。
     */
    /**
     * 口径切换 + raw 写入 — 委派 {@link KLineIngestService}（采集语义）。
     *
     * <p>2026-11-16 去重：此前与 DataBackfillService.tryTencentKLine 各写一遍
     * 同一流程（删旧三周期 + 单事务写 NONE + 因子 + 派生）。差异用
     * {@link KLineIngestService.Options#collect()} 表达。
     */
    private int switchToRaw(String code, List<KLineBar> rawBars) {
        return ingestService().ingestRaw(code, rawBars,
            KLineIngestService.Options.collect());
    }

    /** 懒建入库服务（FactorSink 绑定既有 factorSyncService + force 抑制语义）。 */
    private KLineIngestService ingestService() {
        KLineIngestService local = ingestService;
        if (local != null) return local;
        synchronized (this) {
            if (ingestService == null) {
            ingestService = new KLineIngestService(repo, new KLineIngestService.FactorSink() {
                @Override public void upsertRatioFactors(String code,
                        List<com.jujin.harness.market.store.AdjustmentFactorStore.Factor> fs) {
                    if (factorSyncService != null) factorSyncService.upsertFactors(code, Market.CN, fs);
                }
                @Override public void syncMissing(String code, List<KLineBar> rawBars) {
                    if (factorSyncService == null || forcePassSuppressesFactorSync) return;
                    // force 全市场补齐时抑制 spawn：缺失因子读取侧 raw 兜底（factor=1），
                    // 先让 K 线写库独占限流/写锁，缺口由后续日常采集自愈。
                    // rawBars 透传：调用方刚写库的 raw 序列直接复用，因子线程免读共享库
                    // （私有池隔离后这里读共享库也能过守卫，但省一次查询）。
                    Thread.ofVirtual().name("factor-sync-" + code).start(
                        () -> factorSyncService.syncFromRatioIfMissing(code, rawBars));
                }
            });
            }
        }
        return ingestService;
    }

    /**
     * Collect K-line for a single stock. Returns bars upserted.
     *
     * <p>抢占全局采集闸（审计 F-26）：单码路径同样走 collectIncremental →
     * deleteInvalidBars / switchToRaw 删改序列，与批量采集并发跑同一 code 会产生
     * 混口径/漏删窗口 — 批量在跑时单码请求快速失败，由调用方回报"忙"。
     */
    public int collectOne(String code) throws IOException {
        if (!collecting.compareAndSet(false, true)) {
            throw new IOException("采集已在运行中，单代码采集请稍后重试");
        }
        try {
            return collectIncremental(code);
        } finally {
            collecting.set(false);
        }
    }


    public Set<String> watchlist() { return accountStore.universe(); }
}
