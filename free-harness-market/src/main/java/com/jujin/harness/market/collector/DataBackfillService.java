package com.jujin.harness.market.collector;

import com.jujin.harness.market.cache.AnnouncementsCache;
import com.jujin.harness.market.cache.FundFlowCache;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;

import com.jujin.harness.market.client.BaiduKLineClient;
import com.jujin.harness.market.client.CninfoClient;
import com.jujin.harness.market.client.FundamentalsClient;
import com.jujin.harness.market.client.HiThinkClient;
import com.jujin.harness.market.client.TencentKLineClient;
import com.jujin.harness.market.client.TencentRateLimiter;
import com.jujin.harness.market.client.TickFlowClient;
import com.jujin.harness.market.DataFeed;
import com.jujin.harness.market.http.HttpClientFacade;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.service.MarketDataFacade;
import com.jujin.harness.market.service.StockInfoEnricher;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.TickerNormalizer;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 全量A股数据预采集引擎 — 把 5534 只股票的诊股前置信息拉到本地缓存。
 *
 * <p>与现有 DataFeed/CachedDataReader 体系互补：负责批量预填缓存，
 * 诊股时 CachedDataReader 的 persistent cache 命中就不再走 live fetch。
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

    /** 后台补数配额（单飞 + 最小提交间隔；可观测拒绝；不替代 running 互斥）。 */
    private final com.jujin.harness.kernel.BackgroundTaskQuota backfillQuota =
        com.jujin.harness.kernel.BackgroundTaskQuota.forKind(
            com.jujin.harness.kernel.BackgroundTaskMetrics.BACKFILL);

    private static final Logger LOG = LoggerFactory.getLogger(DataBackfillService.class);

    private static final long API_DELAY_MS = 200;
    /** 公告日期轻量查询不拉取指标，使用更短间隔；其他阶段仍使用 API_DELAY_MS。 */
    private static final long PUBLISH_DATE_DELAY_MS = 50;
    /** 因子引擎需要至少 120 根日 K（用于 MOMENTUM/PRICE52W）。 */
    private static final int MIN_DAILY_BARS_FOR_FACTORS = 120;
    private static final int MAX_CONSECUTIVE_ERRORS = 10;

    /**
     * 退避等待封顶（30 分钟）。
     *
     * <p>2026-11-20 实测教训：旧版把单次等待封顶 180s，而服务端封控是 5 分钟级——
     * 每 180s 重试一次等于"封控期反复敲门"，腾讯把冷却从 30s 一路抬到 308s。
     * 现在等待取**实际剩余冷却原值**并按档倍增，封顶只用于防止退避爆炸。
     */
    static final long MAX_RATE_WAIT_MS = 30 * 60_000L;

    /** 连续退避达到该次数仍被限流 → 暂停（pausedUntil 到点自动续跑），不再占着工作线程。 */
    static final int MAX_RATE_BACKOFFS = 3;

    /** 冷却等待的分段检查粒度（每段检查取消 / 封控是否加长）。 */
    static final long CANCEL_CHECK_SLICE_MS = 1_000L;
    /** 连续限流达到该次数 → 本任务内降速。 */
    static final int RATE_LIMIT_SLOWDOWN_AFTER = 3;
    /** 暂停后自动续跑的延迟（到期自动 resume 一次）。 */
    static final long PAUSE_RECOVERY_DELAY_MS = 10 * 60_000L;

    /** 源端限流——**不是失败**：由 {@link #withRateWait} 消化成"等冷却 + 重试同一段"。 */
    public static final class RateLimitedException extends RuntimeException {
        public RateLimitedException(String message) { super(message); }
    }

    /**
     * 备源拒绝了该代码（锚点校验失败 / 市场不支持）——不是失败，也不能推进水位线：
     * 跳过该码、记 {@code source_rejected}，等主源恢复再补。
     */
    public static final class SourceRejectedException extends RuntimeException {
        public SourceRejectedException(String message) { super(message); }
    }

    /**
     * 无可用深源（腾讯封控/禁用 + 东财不可用）——**不是限流**：不该走退避等待循环，
     * 应立即转 paused 并给出原因（实测：冷却 0s 却报「限流退避 Lv.1 等待 5s」）。
     */
    public static final class NoSourceAvailableException extends RuntimeException {
        public NoSourceAvailableException(String message) { super(message); }
    }

    /** 冷却等待期间被取消——立即退出并把 phase 置 cancelled（不能装死等完）。 */
    public static final class BackfillCancelledException extends RuntimeException {
        public BackfillCancelledException(String message) { super(message); }
    }

    /** 退避 {@value #MAX_RATE_BACKOFFS} 次仍被限流 → 交给上层暂停（pausedUntil 自动续跑）。 */
    public static final class RateLimitPauseException extends RuntimeException {
        private final long waitMs;
        public RateLimitPauseException(long waitMs, String message) {
            super(message);
            this.waitMs = waitMs;
        }
        /** 建议的暂停时长（下一次退避档）。 */
        public long waitMs() { return waitMs; }
    }

    /** 单窗抓取口（测试注入；默认走 {@link #deepenKLineWindow}）。 */
    interface WindowAttempt {
        int run(String code, BackfillWindow.Window w) throws Exception;
    }

    /** 自动续跑口（测试注入；默认 {@link #resumeDeep}）。 */
    interface AutoResume {
        void run();
    }

    private final StockInfoIndex stockInfoIndex;
    private final StockInfoEnricher stockInfoEnricher;
    private final KLineStore klineStore;
    private final TickFlowClient tickFlow;
    private final BaiduKLineClient baiduKLineClient;
    private final TencentKLineClient tencentKLineClient;
    private final HiThinkClient hiThink;
    private final DataFeed dataFeed;
    private final NewsCache newsCache;
    private final FundamentalsStore finDataStore;
    private final FundamentalsClient fundamentalsClient;
    private final FundFlowCache fundFlowCache;
    private final AnnouncementsCache announcementsCache;
    private final CninfoClient cninfoClient;
    private final com.jujin.harness.market.http.HttpClientFacade httpRequester;
    private final AdjustmentFactorSyncService factorSyncService;
    private final Path progressFile;
    /** 深补水位线目录（{@code runtime/backfill/<taskId>.json}，与 progress 同目录）。 */
    private final Path backfillDir;

    private final AtomicBoolean running = new AtomicBoolean(false);
    /** raw 入库服务（懒建——FactorSink 绑定既有 factorSyncService）。 */
    private KLineIngestService ingestService;
    /** 新浪日线客户端（2026-11-15：trySinaKLine 从裸 HTTP 改调本客户端——
     *  统一 1.5s 限速（burst 惩罚窗口）+ 688 量纲修正 + 逐行坏值跳过）。 */
    private final com.jujin.harness.market.client.SinaKLineClient sinaKLineClient =
        new com.jujin.harness.market.client.SinaKLineClient();
    /** 深度备源（腾讯限流/禁用时接管；raw 口径，见类注释）。 */
    private final com.jujin.harness.market.client.EastmoneyKLineClient eastmoneyKLineClient =
        new com.jujin.harness.market.client.EastmoneyKLineClient();
    /** 探针进度落盘节流：上次落盘时间（0 = 本任务还没落过）。 */
    private volatile long lastProbeProgressSaveMs;
    /** 进度落盘口（测试注入以计数写盘次数）。 */
    private volatile java.util.function.Consumer<BackfillProgress> progressSaver = this::saveProgress;

    /** normalizer 拒绝计数（口径/结构不合法，未入市）——进度接口暴露。 */
    private volatile long normalizerRejected;

    /** TickFlow 单码缓存（它一次给最近 2000 根，窗口外层循环不必每窗重拉；task 开始清空）。 */
    private final java.util.concurrent.ConcurrentHashMap<String, List<KLineBar>> tickflowCache =
        new java.util.concurrent.ConcurrentHashMap<>();

    /** 当前取数源（tencent/eastmoney/tickflow）——切换时打日志并在进度里暴露。 */
    private volatile String currentSource = "tencent";

    // ── 粘性降级（2026-11-20 实测：冷却一过又回头撞腾讯 → 封控升级循环） ──
    /** 腾讯连续限流 → 本任务内改用东财到此时间点（0 = 未降级）。 */
    private volatile long preferEastmoneyUntilMs;
    /** 当前降级时长（试探失败时加倍，封顶 2h）。 */
    private volatile long eastmoneyStickMs;
    /** 是否处于粘性降级（到期后允许一次腾讯试探）。 */
    private volatile boolean eastmoneySticky;
    /** 本任务连续腾讯限流次数。 */
    private volatile int consecutiveTencentRateLimits;
    /** 时钟（测试注入）。 */
    private volatile java.util.function.LongSupplier clock = System::currentTimeMillis;
    private volatile boolean cancelled;
    /** If non-null, re-check all stocks for coverage back to this date. */
    volatile LocalDate sinceDate;   // 包可见：深补暂停联动的单测直接摆放状态

    /** 深补阶段暂停标志：某阶段连续失败（多半是源限流）后，本轮不再进入后续阶段。 */
    volatile boolean deepPaused;

    /** 本任务内的每请求间隔（限流后自适应放大）。 */
    private volatile long apiDelayMs = com.jujin.harness.market.collect.CollectSettings.backfillIntervalMs();
    /** 观察值：本任务累计/连续限流次数。 */
    private volatile int rateLimitWaits;
    private volatile int consecutiveRateLimits;
    private volatile boolean slowedDown;
    /** 暂停的自动续跑时间点（0 = 无）；{@code get_backfill_progress} 暴露。 */
    private volatile long pausedUntilMs;
    private volatile String pausedReasonText;
    private volatile Set<String> lastPhases;
    private volatile List<String> lastCodes;
    private final AtomicBoolean autoResumeScheduled = new AtomicBoolean();

    // ── 测试接缝（生产默认走真限流器/真 sleep/真 resume） ──
    private volatile java.util.function.LongSupplier rateCooldownMs =
        () -> TencentRateLimiter.INSTANCE.remainingCooldownMs();
    private volatile java.util.function.LongConsumer rateSleeper = DataBackfillService::sleep;
    private volatile java.util.function.BooleanSupplier tencentBlocked = TencentKLineClient::isBlocked;
    private volatile long pauseRecoveryDelayMs = PAUSE_RECOVERY_DELAY_MS;
    /** 自动续跑失败后的重试间隔（测试注入）。 */
    private volatile long pauseRetryDelayMs = 60_000L;
    private volatile long cancelSliceMs = CANCEL_CHECK_SLICE_MS;
    private volatile WindowAttempt windowAttempt;
    private volatile AutoResume autoResume = this::resumeDeep;

    /** 让路闸门（首启后台补数用）：每个代码执行前调用，由调用方决定是否等待。 */
    public interface Gate { void awaitGo(); }

    private volatile Gate gate;

    public void setGate(Gate gate) {
        this.gate = gate;
    }

    @Inject
    public DataBackfillService(
            @Inject("dataRoot") Path dataRoot,
            StockInfoIndex stockInfoIndex,
            StockInfoEnricher stockInfoEnricher,
            KLineStore klineStore,
            TickFlowClient tickFlow,
            BaiduKLineClient baiduKLineClient,
            TencentKLineClient tencentKLineClient,
            HiThinkClient hiThink,
            DataFeed dataFeed,
            NewsCache newsCache,
            FundamentalsStore finDataStore,
            FundamentalsClient fundamentalsClient,
            FundFlowCache fundFlowCache,
            AnnouncementsCache announcementsCache,
            CninfoClient cninfoClient,
            com.jujin.harness.market.http.HttpClientFacade httpRequester,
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
        this.progressFile = dataRoot.resolve("runtime/backfill/progress.json");
        this.backfillDir = dataRoot.resolve("runtime/backfill");
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    public boolean isRunning() { return running.get(); }

    /**
     * 当前暂停原因（{@code get_backfill_progress} 用）：深补连续失败 / 源限流冷却；
     * 没暂停返回 null。
     */
    public String pausedReason() {
        if (deepPaused) {
            String base = pausedReasonText != null ? pausedReasonText : "深补连续失败";
            return base + "（水位线已保存，可续跑"
                + (pausedUntilMs > 0 ? "；" + pausedUntilIso() + " 自动续跑" : "") + "）";
        }
        if (TencentKLineClient.isBlocked()) {
            long sec = TencentRateLimiter.INSTANCE.remainingCooldownMs() / 1000;
            return "数据源限流冷却中（剩余 " + sec + "s）";
        }
        return null;
    }

    /** 暂停的自动续跑时间点（epoch ms；无暂停 → null）。 */
    public Long pausedUntil() {
        long v = pausedUntilMs;
        return v > 0 ? v : null;
    }

    /** 同上，CN 时区 ISO（工具返回里给人/模型看的）。 */
    public String pausedUntilIso() {
        long v = pausedUntilMs;
        if (v <= 0) return null;
        return java.time.Instant.ofEpochMilli(v)
            .atZone(com.jujin.harness.market.TimeUtils.CN_ZONE).toString();
    }

    /** 观察：本任务当前每请求间隔。 */
    long apiDelayMs() { return apiDelayMs; }

    /** 当前取数源（tencent/eastmoney）——进度接口暴露，便于解释"这批是哪个源补的"。 */
    public String currentSource() { return currentSource; }

    /** normalizer 拒绝计数（源口径未知/结构不合法，未写库）。 */
    public long normalizerRejected() { return normalizerRejected; }

    /** 写库时按当前源选 spec（东财=手→canonical 由 normalizer 换算；腾讯/新浪出口即 canonical）。 */
    private com.jujin.harness.market.normalize.SourceSpec sourceSpecForWrite() {
        return "eastmoney".equals(currentSource)
            ? com.jujin.harness.market.normalize.Sources.EASTMONEY
            : com.jujin.harness.market.normalize.Sources.TENCENT;
    }

    /** 腾讯可用：未禁用、未封控、健康度达标。 */
    boolean tencentUsable() {
        if (com.jujin.harness.market.collect.CollectSettings.tencentDisabled()) return false;
        // 粘性降级：冷却结束也不回腾讯（否则"冷却→重试→再封"循环，东财永远用不上）
        if (eastmoneySticky && clock.getAsLong() < preferEastmoneyUntilMs) return false;
        if (tencentBlocked.getAsBoolean()) return false;
        return com.jujin.harness.market.health.SourceHealth.available("tencent", "kline_day");
    }

    /** 腾讯限流事件：连续 2 次或封控等级 ≥2 → 本任务粘性降级到东财。 */
    void noteTencentRateLimit() {
        consecutiveTencentRateLimits++;
        int level = com.jujin.harness.market.client.TencentRateLimiter.INSTANCE.blockLevel();
        if (consecutiveTencentRateLimits >= 2 || level >= 2) {
            stickToEastmoney(false);
        }
    }

    /** 腾讯取数成功：若正处于"到期试探"，恢复腾讯为主源。 */
    void noteTencentSuccess() {
        consecutiveTencentRateLimits = 0;
        if (!eastmoneySticky || clock.getAsLong() < preferEastmoneyUntilMs) return;
        eastmoneySticky = false;
        preferEastmoneyUntilMs = 0;
        eastmoneyStickMs = 0;
        LOG.info("[deep] 腾讯试探成功，恢复为主源");
    }

    /** 置/顺延粘性降级（doubling=true 表示试探失败后的顺延加倍）。 */
    void stickToEastmoney(boolean doubled) {
        long base = com.jujin.harness.market.collect.CollectSettings.backfillTencentRetryAfterMs();
        long dur = doubled && eastmoneyStickMs > 0
            ? Math.min(eastmoneyStickMs * 2, 7_200_000L)
            : base;
        eastmoneyStickMs = dur;
        preferEastmoneyUntilMs = clock.getAsLong() + dur;
        eastmoneySticky = true;
        consecutiveTencentRateLimits = 0;
        LOG.info("[deep] 腾讯连续限流，本任务 {} 分钟内改用东财{}", dur / 60_000,
            doubled ? "（试探失败，顺延 " + dur / 60_000 + " 分钟）" : "");
    }

    /** 腾讯试探期间的非限流失败：同样继续用东财（原时长顺延），避免回头再撞。 */
    void noteTencentProbeFailure(String why) {
        if (!eastmoneySticky) return;
        stickToEastmoney(false);
        LOG.warn("[deep] 腾讯试探失败（{}），继续用东财 {} 分钟", why, eastmoneyStickMs / 60_000);
    }

    /** 东财可用（健康度；无封控概念，限流是固定间隔）。 */
    boolean eastmoneyUsable() {
        return com.jujin.harness.market.health.SourceHealth.available("eastmoney", "kline_day");
    }

    /** TickFlow 可用：有 key、健康度达标；深度是否够由 {@link #tickflowCanServe} 再判。 */
    boolean tickflowUsable() {
        return tickFlow != null && tickFlow.enabled()
            && com.jujin.harness.market.health.SourceHealth.available("tickflow", "kline_day");
    }

    /** TickFlow 单次最多 2000 根（≈2019-01-18 起）→ 更老的部分由取数处按"深度不足"拒绝，不做假覆盖。 */
    boolean tickflowCanServe(LocalDate from) {
        return tickflowUsable();
    }

    /** 本窗选源：运维强制源优先（`collect.backfill.source`），否则按优先级自动。 */
    KLineSourceRouter.Route route(LocalDate from) {
        boolean tf = tickflowCanServe(from);
        var forced = KLineSourceRouter.force(com.jujin.harness.market.collect.CollectSettings.backfillSource(),
            tencentUsable(), eastmoneyUsable(), tf);
        if (forced != null) return forced;
        return KLineSourceRouter.choose(tencentUsable(), eastmoneyUsable(), tf);
    }

    /** 记录当前源并在切换时打一行日志（同一任务内只在首次切换打）。 */
    void noteSource(String source, String reason) {
        String prev = currentSource;
        if (source.equals(prev)) return;
        currentSource = source;
        LOG.info("[deep] 源切换 {} → {}（{}）", prev, source,
            reason != null ? reason : "主源恢复");
    }

    /** 观察：本任务累计限流等待次数。 */
    int rateLimitWaits() { return rateLimitWaits; }

    /** 测试接缝：限流冷却来源 / 等待实现 / 是否被限流。 */
    void setRateHooksForTests(java.util.function.LongSupplier cooldownMs,
                              java.util.function.LongConsumer sleeper,
                              java.util.function.BooleanSupplier blocked) {
        if (cooldownMs != null) this.rateCooldownMs = cooldownMs;
        if (sleeper != null) this.rateSleeper = sleeper;
        if (blocked != null) this.tencentBlocked = blocked;
    }

    /** 测试接缝：暂停自动续跑延迟与动作。 */
    void setPauseRecoveryForTests(long delayMs, AutoResume resume) {
        this.pauseRecoveryDelayMs = delayMs;
        if (resume != null) this.autoResume = resume;
    }

    /** 测试接缝：只置暂停时间点，不启动监督线程。 */
    void pauseForRecoveryForTestsNoScheduler(long delayMs) {
        pausedUntilMs = System.currentTimeMillis() + Math.max(0, delayMs);
    }

    /** 测试接缝：直接触发进度落盘（验证 pausedUntil 盖章）。 */
    void saveProgressForTests(BackfillProgress p) { saveProgress(p); }

    /** 测试接缝：续跑失败后的重试间隔。 */
    void setPauseRetryDelayForTests(long ms) {
        this.pauseRetryDelayMs = Math.max(1L, ms);
    }

    /** 是否处于粘性降级（本任务内以内存值；进度接口暴露）。 */
    public boolean eastmoneySticky() { return eastmoneySticky; }

    /** 观察：粘性降级到期时间点（0 = 未降级）。 */
    long preferEastmoneyUntilMs() { return preferEastmoneyUntilMs; }

    /** 测试接缝：注入进度落盘口。 */
    void setProgressSaverForTests(java.util.function.Consumer<BackfillProgress> saver) {
        if (saver != null) this.progressSaver = saver;
    }

    /**
     * 探针进度是否该落盘：每 20 只或每 10 秒一次——5533 只逐只写盘太贵，
     * 崩溃最多丢 20 只的**展示**进度（水位线仍逐只持久化，续跑不受影响）。
     */
    static boolean shouldSaveProbeProgress(int done, long nowMs, long lastSaveMs) {
        return done > 0 && (done % 20 == 0 || (lastSaveMs > 0 && nowMs - lastSaveMs >= 10_000L));
    }

    /** 探针处理完一只：+1 并按节流落盘。 */
    private void noteProbeProcessed(BackfillProgress progress) {
        if (progress == null) return;
        progress.probesDone++;
        long now = System.currentTimeMillis();
        if (shouldSaveProbeProgress(progress.probesDone, now, lastProbeProgressSaveMs)) {
            progressSaver.accept(progress);
            lastProbeProgressSaveMs = now;
        }
    }

    /** 测试接缝：注入时钟。 */
    void setClockForTests(java.util.function.LongSupplier clock) {
        if (clock != null) this.clock = clock;
    }

    /** 测试接缝：单窗抓取实现。 */
    void setWindowAttemptForTests(WindowAttempt attempt) {
        this.windowAttempt = attempt;
    }

    /** 测试接缝：冷却等待的分段检查粒度。 */
    void setCancelSliceForTests(long ms) {
        this.cancelSliceMs = Math.max(1, ms);
    }
    public void cancel() { cancelled = true; }

    /**
     * 限流等待 + 重试同一段（限流不是失败）。
     *
     * <p>三条纪律（2026-11-20 实测教训：封控期每 180s 重试一次 = 反复敲门，腾讯把冷却
     * 从 30s 抬到 308s）：
     * <ol>
     *   <li><b>限流中不发请求</b>：{@link #tencentBlocked} 为真时直接等，不"先打一发再说"；</li>
     *   <li><b>等待取实际剩余冷却</b>（{@code remainingCooldownMs()}），加 0–20% 抖动，
     *       不再封顶 180s；跨轮次指数退避 1×→2×→4×…（封顶 {@value #MAX_RATE_WAIT_MS}ms），
     *       日志 {@code [deep] 限流退避 Lv.N：等待 Ns}；</li>
     *   <li><b>退避 {@value #MAX_RATE_BACKOFFS} 次仍被限流</b> → 抛
     *       {@link RateLimitPauseException}，由调用方置 pausedUntil 并交后台定时器续跑，
     *       不再永久占着工作线程死磕。</li>
     * </ol>
     * 非限流异常原样抛给调用方（那才是失败，计数/暂停）。
     */
    <T> T withRateWait(String what, java.util.concurrent.Callable<T> attempt) throws Exception {
        int level = 0;   // 本段已完成的退避次数（1× → 2× → 4× …）
        while (true) {
            try {
                T out = attempt.call();
                consecutiveRateLimits = 0;
                return out;
            } catch (RateLimitedException e) {
                // 落到下面按限流处理（源路由判定当前不可用/请求期间被风控）
            }
            rateLimitWaits++;
            consecutiveRateLimits++;
            if (!slowedDown && consecutiveRateLimits >= RATE_LIMIT_SLOWDOWN_AFTER) {
                slowedDown = true;
                long baseInterval = com.jujin.harness.market.collect.CollectSettings.backfillIntervalMs();
                apiDelayMs = Math.min(baseInterval * 2,
                    com.jujin.harness.market.collect.CollectSettings.MAX_BACKFILL_INTERVAL_MS);
                LOG.info("[deep] 降速至 {}ms/请求（限流）", apiDelayMs);
            }
            long wait = nextBackoffWaitMs(level);
            if (level >= MAX_RATE_BACKOFFS) {
                throw new RateLimitPauseException(wait,
                    "限流退避 " + MAX_RATE_BACKOFFS + " 次仍被限流");
            }
            long cd = rateCooldownMs != null ? Math.max(0, rateCooldownMs.getAsLong()) : 0L;
            LOG.info("[deep] {} 限流退避 Lv.{}：等待 {}s（剩余冷却 {}s，限流不算失败，水位线不推进）",
                what, level + 1, wait / 1000, cd / 1000);
            if (!awaitRateCooldown(wait)) {
                throw new BackfillCancelledException("已取消（限流冷却等待中）");
            }
            level++;
        }
    }

    /**
     * 分段冷却等待：每 {@value #CANCEL_CHECK_SLICE_MS}ms 醒一次检查 {@code cancelled}
     * （DELETE /api/data/backfill 要能立刻生效，不能装死等完一整段冷却），
     * 顺带检查封控是否被别处加长（{@code remainingCooldownMs()} 变大时延长本次等待）。
     *
     * @return false = 等待期间被取消
     */
    boolean awaitCancellable(long totalMs) {
        return awaitInterruptible(totalMs, false);
    }

    /**
     * 冷却等待专用：分段睡眠 + 取消检查，**并且**若封控被别处加长（新一次风控检测）
     * 则延长本次等待。
     *
     * <p>注意：只有冷却等待能"延长"——普通的每请求 pacing（{@code apiDelayMs}）与片间休息
     * 绝不能看腾讯冷却，否则腾讯在被封时会把 500ms 的 pacing 放大成几分钟（实测：
     * 探针 pacing 被 Tencent 冷却 319s 拖死，probesDone 卡在 1）。
     */
    private boolean awaitRateCooldown(long totalMs) {
        return awaitInterruptible(totalMs, true);
    }

    private boolean awaitInterruptible(long totalMs, boolean extendToCooldown) {
        long remaining = Math.max(0, totalMs);
        long base = remaining;
        while (remaining > 0) {
            if (cancelled) return false;
            long slice = Math.min(remaining, Math.max(50, cancelSliceMs));
            rateSleeper.accept(slice);
            remaining -= slice;
            if (cancelled) return false;
            if (!extendToCooldown) continue;
            long cd = rateCooldownMs != null ? rateCooldownMs.getAsLong() : 0L;
            // 封控被别处加长（新一次风控检测）→ 跟上；普通倒计时（cd 变小）不触发
            if (cd > remaining && cd > base) remaining = Math.min(cd, MAX_RATE_WAIT_MS);
        }
        return !cancelled;
    }

    /**
     * 下一次退避等待：base = 实际剩余冷却（无冷却时 5s），按 {@code 2^level} 倍增，
     * 加 0–20% 抖动，封顶 {@value #MAX_RATE_WAIT_MS}ms。
     */
    long nextBackoffWaitMs(int level) {
        long cd = rateCooldownMs != null ? Math.max(0, rateCooldownMs.getAsLong()) : 0L;
        long base = cd > 0 ? cd : 5_000L;
        long factor = 1L << Math.min(Math.max(level, 0), 8);
        long raw = Math.min(base * factor, MAX_RATE_WAIT_MS);
        long jitter = (long) (raw * (java.util.concurrent.ThreadLocalRandom.current().nextDouble() * 0.2));
        return Math.min(raw + jitter, MAX_RATE_WAIT_MS);
    }

    /** 单码单窗（含限流等待重试）。限流在内部消化，调用方的连续失败计数永远看不到它。 */
    int deepenOne(String code, BackfillWindow.Window w) throws Exception {
        var attempt = windowAttempt;
        return withRateWait(code + "@" + w, () -> attempt != null
            ? attempt.run(code, w) : deepenKLineWindow(code, w));
    }

    /** 暂停（真失败）→ 记录 pausedUntil 并挂一个到点自动续跑的虚拟线程。 */
    void pauseForRecovery(String reason) {
        pauseForRecovery(reason, pauseRecoveryDelayMs);
    }

    /** 暂停并指定续跑延迟（限流退避用：延迟 = 下一次退避档）。 */
    void pauseForRecovery(String reason, long delayMs) {
        deepPaused = true;
        pausedReasonText = reason;
        long delay = Math.max(0, delayMs);
        pausedUntilMs = System.currentTimeMillis() + delay;
        LOG.warn("[deep] 暂停：{}；{}s 后自动续跑（水位线已保存）", reason, delay / 1000);
        scheduleAutoResume();
    }

    /**
     * 安排自动续跑（**幂等且可重入**）：全局最多一个监督线程，反复暂停只更新
     * {@code pausedUntilMs}；线程循环到"到期且没有任务在跑"才真正 resume。
     *
     * <p>2026-11-21 实测教训：旧实现一个线程只处理一次就退出，且用 CAS 防重入——
     * resume 期间又发生暂停时新定时器被丢掉，日志承诺"46s 后续跑"却 3 小时零动作。
     */
    private void scheduleAutoResume() {
        if (autoResumeScheduled.compareAndSet(false, true)) {
            Thread.ofVirtual().name("backfill-auto-resume").start(this::autoResumeLoop);
        }
    }

    /** 监督循环：等冷却 → 等任务收尾 → resume；失败按 {@link #pauseRetryDelayMs} 重试。 */
    private void autoResumeLoop() {
        try {
            while (!cancelled) {
                if (!deepPaused) return;                       // 已恢复或新一轮任务接管
                long left = pausedUntilMs - clock.getAsLong();
                if (left > 0) {
                    Thread.sleep(Math.min(left, 5_000L));
                    continue;
                }
                if (running.get()) {                           // 等当前 runBackfill 收尾
                    Thread.sleep(5_000L);
                    continue;
                }
                if (cancelled || !deepPaused) return;
                LOG.info("[deep] 暂停到期，自动续跑（{}）", pausedReasonText);
                try {
                    autoResume.run();
                } catch (Throwable t) {
                    // 异常必须留痕（旧实现中断只打 WARN 且不再重试 → 永久空转）
                    LOG.error("[deep] 自动续跑失败，{}s 后重试: {}",
                        pauseRetryDelayMs / 1000, t.getMessage(), t);
                    pausedUntilMs = clock.getAsLong() + Math.max(1_000L, pauseRetryDelayMs);
                }
                // resume 返回后：若期间又设置了暂停（deepPaused 仍 true 且 until 在未来），循环继续
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            LOG.error("[deep] 自动续跑线程异常退出", t);
        } finally {
            autoResumeScheduled.set(false);
            // 退出瞬间若仍有未处理的暂停（例如刚置位），重新武装，绝不丢定时器
            if (deepPaused && !cancelled) scheduleAutoResume();
        }
    }

    /** 进程重启后的续跑判定：磁盘进度是 paused 且 pausedUntil 已过 → 启动时自动续跑一次。 */
    public static boolean shouldResumeOnStartup(BackfillProgress p, long nowMs) {
        if (p == null || !"paused".equals(p.status)) return false;
        if (p.pausedUntil == null || p.pausedUntil.isBlank()) return false;
        try {
            return java.time.Instant.parse(p.pausedUntil).toEpochMilli() <= nowMs;
        } catch (Exception e) {
            return false;
        }
    }

    /** 测试/观测：后台补数配额。 */
    com.jujin.harness.kernel.BackgroundTaskQuota backgroundQuota() { return backfillQuota; }

    /** 记录一次补数终态（completed → completed；其余非成功终态 → failed）。 */
    void recordBackfillOutcome(BackfillProgress p) {
        if (p != null && "completed".equals(p.status)) {
            com.jujin.harness.kernel.BackgroundTaskMetrics.completed(
                com.jujin.harness.kernel.BackgroundTaskMetrics.BACKFILL);
        } else {
            com.jujin.harness.kernel.BackgroundTaskMetrics.failed(
                com.jujin.harness.kernel.BackgroundTaskMetrics.BACKFILL);
        }
    }

    /** 深补续跑（保留 sinceDate 语义——普通 {@link #resume} 会把 sinceDate 清成 null）。 */
    public BackfillProgress resumeDeep() {
        if (running.get()) {
            com.jujin.harness.kernel.BackgroundTaskMetrics.rejected(
                com.jujin.harness.kernel.BackgroundTaskMetrics.BACKFILL);
            return loadProgress();
        }
        var __lease = backfillQuota.tryAcquire();
        if (!__lease.acquired()) return loadProgress();
        try {

        if (!running.compareAndSet(false, true)) {
            LOG.warn("Backfill already running — auto resume skipped");
            return loadProgress();
        }
        String saved = loadProgress().sinceDate;
        cancelled = false;
        this.sinceDate = saved != null ? LocalDate.parse(saved) : null;
        try {
            return runBackfill(lastPhases, lastCodes, false);
        } finally {
            this.sinceDate = null;
            running.set(false);
        }

        } finally {
            recordBackfillOutcome(loadProgress());
            __lease.close();
        }
}

    /**
     * 启动回填。
     *
     * @param phases   要运行的阶段列表。null 或空表示全部。
     * @param codes    限定股票列表。null 或空表示全部 CN 股票。
     * @param sinceDate 如果非 null，检查数据覆盖范围是否回退至此日期，
     *                  已有足够数据则跳过。同时重置进度状态使阶段重新运行。
     */
    public BackfillProgress backfill(Set<String> phases, List<String> codes, LocalDate sinceDate) {
        if (running.get()) {
            com.jujin.harness.kernel.BackgroundTaskMetrics.rejected(
                com.jujin.harness.kernel.BackgroundTaskMetrics.BACKFILL);
            return loadProgress();
        }
        var __lease = backfillQuota.tryAcquire();
        if (!__lease.acquired()) return loadProgress();
        try {

        if (!running.compareAndSet(false, true)) {
            LOG.warn("Backfill already running");
            return loadProgress();
        }
        com.jujin.harness.kernel.BackgroundTaskMetrics.started(
            com.jujin.harness.kernel.BackgroundTaskMetrics.BACKFILL);
        cancelled = false;
        this.sinceDate = sinceDate;
        try {
            return runBackfill(phases, codes);
        } finally {
            this.sinceDate = null;
            running.set(false);
        }

        } finally {
            recordBackfillOutcome(loadProgress());
            __lease.close();
        }
}

    /**
     * 续跑回填（启动自愈用）— **不重置 phase**，让持久化的 doneCodes 生效，
     * 跳过已完成的代码。与 {@link #backfill} 的区别仅在于不清 phase 状态。
     */
    public BackfillProgress resume(Set<String> phases, List<String> codes) {
        if (running.get()) {
            com.jujin.harness.kernel.BackgroundTaskMetrics.rejected(
                com.jujin.harness.kernel.BackgroundTaskMetrics.BACKFILL);
            return loadProgress();
        }
        var __lease = backfillQuota.tryAcquire();
        if (!__lease.acquired()) return loadProgress();
        try {

        if (!running.compareAndSet(false, true)) {
            LOG.warn("Backfill already running — resume skipped");
            return loadProgress();
        }
        com.jujin.harness.kernel.BackgroundTaskMetrics.started(
            com.jujin.harness.kernel.BackgroundTaskMetrics.BACKFILL);
        cancelled = false;
        this.sinceDate = null;
        try {
            return runBackfill(phases, codes, false);
        } finally {
            this.sinceDate = null;
            running.set(false);
        }

        } finally {
            recordBackfillOutcome(loadProgress());
            __lease.close();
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
        deepPaused = false;   // 每次任务重新给一次机会（上次的暂停不跨任务）
        pausedUntilMs = 0;
        pausedReasonText = null;
        tickflowCache.clear();                                  // 新任务：TickFlow 缓存作废
        lastProbeProgressSaveMs = System.currentTimeMillis();   // 探针进度 10s 节流的起点
        lastPhases = phases;
        lastCodes = codes;

        var progress = loadProgress();
        progress.requestedPhases = phases == null
            ? new LinkedHashSet<>() : new LinkedHashSet<>(phases);
        String prevSince = progress.sinceDate;
        // 深补任务身份：同 sinceDate = 续跑（水位线 + doneCodes 都要活下来），换 sinceDate = 新任务
        boolean sameDeepTask = sinceDate != null && sinceDate.toString().equals(prevSince);
        // 新任务重置被请求的 phase（2026-11-15 修复）：旧实现里 phase 一旦 done 且
        // completed>=total，后续所有回补都被"already done/skipping"跳过——news 缓存
        // 因此永远停在 14 个文件。断点续跑语义保留在单次任务内（phase 内 skip 已补代码）。
        // resume 路径（resetPhases=false）跳过重置，让 doneCodes 续跑。
        // 深补续跑（sameDeepTask）同样不重置——否则 doneCodes 被清空，水位线续跑白做。
        if (resetPhases && phases != null && !sameDeepTask) {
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

        if (sinceDate != null) {
            // 深补：窗口外层 / 代码内层 + 水位线（docs/first-run.md「倒序深补与水位线」）。
            // 只有 kline_daily 与 fundamentals 走深度；周/月线由 POST /api/data/periods/rebuild
            // 从日线派生，不逐只拉（旧链路逐只拉是纯浪费）。
            runDeep(progress, allCodes, phases, "kline_daily", sameDeepTask);
            runDeep(progress, allCodes, phases, "fundamentals", sameDeepTask);
            if (phases != null && (phases.contains("kline_weekly") || phases.contains("kline_monthly"))) {
                LOG.info("[deep] kline_weekly/monthly 走 POST /api/data/periods/rebuild 派生，本任务跳过");
            }
            runPhaseIfRequested(phases, progress, "stock_info", allCodes, this::backfillStockInfo, "行业/概念富化");
            runPhaseIfRequested(phases, progress, "news", allCodes, this::backfillNews, "新闻");
            runPhaseIfRequested(phases, progress, "fundflow", allCodes, this::backfillFundFlow, "资金流");
            runPhaseIfRequested(phases, progress, "announcements", allCodes, this::backfillAnnouncements, "公告");
        } else {
            runPhaseIfRequested(phases, progress, "stock_info", allCodes, this::backfillStockInfo, "行业/概念富化");
            runPhaseIfRequested(phases, progress, "kline_daily", allCodes, this::backfillKLineDaily, "K线日线");
            runPhaseIfRequested(phases, progress, "kline_weekly", allCodes, this::backfillKLineWeekly, "K线周线");
            runPhaseIfRequested(phases, progress, "kline_monthly", allCodes, this::backfillKLineMonthly, "K线月线");
            runPhaseIfRequested(phases, progress, "fundamentals", allCodes, this::backfillFundamentals, "基本面");
            runPhaseIfRequested(phases, progress, "news", allCodes, this::backfillNews, "新闻");
            runPhaseIfRequested(phases, progress, "fundflow", allCodes, this::backfillFundFlow, "资金流");
            runPhaseIfRequested(phases, progress, "announcements", allCodes, this::backfillAnnouncements, "公告");
        }

        progress.status = cancelled ? "cancelled" : (deepPaused ? "paused" : "completed");
        progress.completedAt = Instant.now().toString();
        saveProgress(progress);
        // 历史 K线/财报被改写 → 面板失效（新闻/资金流不影响面板，不 bump）
        if (phases == null || phases.contains("kline_daily") || phases.contains("fundamentals")) {
            var rev = com.jujin.harness.kernel.FactorPanelRevision.bump(
                com.jujin.harness.kernel.DataLayout.runtimeDir());
            LOG.info("Factor panel revision bumped to {}", rev);
        }
        LOG.info("Backfill completed. {} phases done.", progress.phases.size());
        return progress;
    }

    // ═══════════════════════════════════════════════════════════════
    // 倒序深补：窗口外层 / 代码内层 + 水位线
    // ═══════════════════════════════════════════════════════════════

    /**
     * 深补一个 topic。只有 {@code kline_daily} 与 {@code fundamentals} 参与；
     * 周/月线由日用 {@code POST /api/data/periods/rebuild} 派生。
     */
    void runDeep(BackfillProgress progress, List<String> allCodes,
                 Set<String> phases, String topic, boolean sameTask) {
        if (cancelled) return;
        // 上一阶段因连续失败暂停 → 本轮不再继续跑后面的阶段（别再拿限流打脸）。
        // 水位线已落盘，下次触发按它续跑。
        if (deepPaused) {
            LOG.info("[deep] 上一阶段已暂停，本轮不再继续（可续跑）");
            return;
        }
        if (phases != null && !phases.isEmpty() && !phases.contains(topic)) return;
        // 深补任务只覆盖这两个；别把 kline_weekly 之类也当深度阶段
        if (!BackfillWatermark.TOPIC_KLINE.equals(topic)
            && !BackfillWatermark.TOPIC_FUNDAMENTALS.equals(topic)) return;

        var phase = progress.phases.computeIfAbsent(topic, k -> new PhaseProgress());
        if (!sameTask) {
            phase.status = "pending";
            phase.completed = 0;
            phase.errors.clear();
            phase.doneCodes.clear();
            LOG.info("[deep] {} 新任务（since={}）— 清空进度", topic, sinceDate);
        }
        phase.status = "running";
        phase.total = allCodes.size();
        phase.completed = phase.doneCodes.size();
        progress.sinceDate = sinceDate.toString();
        saveProgress(progress);

        if (BackfillWatermark.TOPIC_KLINE.equals(topic)) {
            runDeepKLine(progress, phase, allCodes);
        } else {
            runDeepFundamentals(progress, phase, allCodes);
        }
    }

    /** 日线倒序深补：窗口从近到远，先把最近窗口在全市场跑一遍再进更老窗口。 */
    private void runDeepKLine(BackfillProgress progress, PhaseProgress phase, List<String> allCodes) {
        var windows = BackfillWindow.split(sinceDate, com.jujin.harness.market.TimeUtils.nowCn(),
            TencentKLineClient.PAGE_SIZE,
            d -> com.jujin.harness.market.TradingCalendar.isTradingDay(d, Market.CN));
        if (windows.isEmpty()) {
            phase.status = "done";
            saveProgress(progress);
            LOG.info("[deep] kline: since={} 不早于今天，无需深补", sinceDate);
            return;
        }
        // nightOnly：白天不推进（22:00–07:00 CN 才跑），置 pausedUntil 到下一个 22:00
        if (com.jujin.harness.market.collect.CollectSettings.backfillNightOnly()) {
            long delay = nightPauseDelayMs(
                java.time.LocalDateTime.now(com.jujin.harness.market.TimeUtils.CN_ZONE));
            if (delay > 0) {
                LOG.info("[deep] nightOnly：当前不在 22:00–07:00，暂停 {}min 后自动续跑", delay / 60_000);
                pauseForRecovery("nightOnly：仅 22:00–07:00 推进", delay);
                phase.status = "paused";
                saveProgress(progress);
                return;
            }
        }
        var watermarkFile = BackfillWatermark.fileFor(backfillDir, sinceDate);
        var wm = BackfillWatermark.load(watermarkFile, sinceDate);
        LOG.info("[deep] kline: {} 窗口（{} → {}），{} 只代码，水位线 {}",
            windows.size(), windows.get(0).to(), sinceDate, allCodes.size(), watermarkFile);

        progress.stage = "seeding";
        saveProgress(progress);
        // 水位线播种：库中已有数据就是"已覆盖"，别再向源端重拉一遍
        var probes = new ArrayList<Probe>();
        var seed = seedWatermarks(wm, BackfillWatermark.TOPIC_KLINE, allCodes,
            code -> klineStore.earliestDate(code, Market.CN, KLineStore.Period.DAILY), probes);
        LOG.info("[deep] 播种：已覆盖 {} 只 / 待探针 {} 只（上市前未知）/ 待补 {} 只",
            seed.covered(), seed.probe(), seed.pending());
        progress.probesTotal = probes.size();
        progress.probesDone = 0;
        progress.stage = probes.isEmpty() ? "windows" : "probing";
        saveProgress(progress);

        // 上市前探针：每只只在 [since, earliest) 上打 1–2 次请求，问源端有没有更老的数据
        if (!probes.isEmpty() && !deepPaused) {
            var trading = (java.util.function.Predicate<LocalDate>)
                d -> com.jujin.harness.market.TradingCalendar.isTradingDay(d, Market.CN);
            int listedLate = probeListedLate(wm, probes, trading,
                (code, from, to) -> {
                    var bars = fetchDeepBars(code, from, to);
                    return bars != null ? bars : java.util.List.<KLineBar>of();
                }, phase, this::ingestProbeBars, progress);
            LOG.info("[deep] 上市前探针完成：{} 只确认「上市前无数据」，其余 {} 只按真缺口补",
                listedLate, probes.size() - listedLate);
            progress.stage = "windows";
            saveProgress(progress);
            phase.completed = countFullyCovered(wm, allCodes, phase);
            wm.save(watermarkFile);
            saveProgress(progress);
        }

        int stillPending = 0;
        for (String code : allCodes) {
            if (!wm.coversTo(BackfillWatermark.TOPIC_KLINE, code, sinceDate)) stillPending++;
        }
        if (stillPending == 0) {
            // 一个请求都不发（或探针已把上市前无数据的码播成覆盖）
            phase.completed = allCodes.size();
            phase.doneCodes.addAll(allCodes);
            phase.status = "done";
            progress.stage = "done";
            wm.save(watermarkFile);
            saveProgress(progress);
            LOG.info("[deep] === kline deep done: {}/{} 只已覆盖到 {}（无需请求）===",
                phase.completed, allCodes.size(), sinceDate);
            return;
        }

        int consecutiveErrors = 0;
        int windowIndex = 0;
        for (var w : windows) {
            if (cancelled) { phase.status = "cancelled"; saveProgress(progress); return; }
            windowIndex++;
            progress.stage = "windows";
            progress.windowIndex = windowIndex;
            progress.windowTotal = windows.size();
            saveProgress(progress);
            LOG.info("[deep] kline window {}/{} {} — {} codes", windowIndex, windows.size(), w,
                allCodes.size());
            int doneHere = 0;
            var chunks = chunkCodes(allCodes,
                com.jujin.harness.market.collect.CollectSettings.backfillChunkSize());
            long chunkRest = com.jujin.harness.market.collect.CollectSettings.backfillChunkRestMs();
            for (var chunk : chunks) {
                if (chunks.size() > 1) {
                    LOG.info("[deep] 分片 {}/{}：{}..{} → 片间休息 {}s", chunk.index(), chunks.size(),
                        chunk.codes().get(0), chunk.codes().get(chunk.codes().size() - 1),
                        chunkRest / 1000);
                }
            for (String code : chunk.codes()) {
                if (cancelled) { phase.status = "cancelled"; wm.save(watermarkFile); saveProgress(progress); return; }
                if (phase.doneCodes.contains(code)) continue;          // 已连续覆盖到 since
                if (wm.coversTo(BackfillWatermark.TOPIC_KLINE, code, w.from())) continue; // 本窗做过
                var gateNow = gate;
                if (gateNow != null) gateNow.awaitGo();
                if (cancelled) { phase.status = "cancelled"; wm.save(watermarkFile); saveProgress(progress); return; }
                try {
                    int bars = deepenOne(code, w);   // 限流在内部等冷却重试，不算失败
                    if (bars == 0) {
                        // 源端无此段（停牌/退市/该段无数据）：不算成功也不算失败，
                        // 水位线照常推进（否则永远卡住），但留档给覆盖报告
                        wm.markSegmentMissing(BackfillWatermark.TOPIC_KLINE, code, w);
                        LOG.info("[deep] {} 源端无此段 {} — 跳过并记档", code, w);
                    } else {
                        wm.markCovered(BackfillWatermark.TOPIC_KLINE, code, w.from());
                    }
                    doneHere++;
                    consecutiveErrors = 0;
                } catch (SourceRejectedException e) {
                    // 备源拒绝（锚点不一致/市场不支持）：跳过该码、不推进水位线、不算失败
                    phase.sourceRejected++;
                    consecutiveErrors = 0;
                    LOG.warn("[deep] {} 备源拒绝（source_rejected）：{}", code, e.getMessage());
                } catch (BackfillCancelledException e) {
                    // 冷却等待中被取消（DELETE /api/data/backfill）→ 立即停，不留 running
                    LOG.info("[deep] 取消：{}", e.getMessage());
                    phase.status = "cancelled";
                    wm.save(watermarkFile);
                    saveProgress(progress);
                    return;
                } catch (NoSourceAvailableException e) {
                    // 双源都不可用 ≠ 限流：不走退避循环，立即暂停并说明原因
                    LOG.warn("[deep] {} 无可用深源 → 暂停，{}s 后自动续跑（{}）",
                        code, pauseRecoveryDelayMs / 1000, e.getMessage());
                    pauseForRecovery("无可用深源（腾讯封控/东财不可用）");
                    wm.save(watermarkFile);
                    phase.status = "paused";
                    saveProgress(progress);
                    return;
                } catch (RateLimitPauseException e) {
                    // 退避 3 次仍被限流：不占线程，置 pausedUntil 交后台定时器续跑
                    LOG.warn("[deep] {} 限流退避 {} 次仍被限流 → 暂停 {}s 后自动续跑",
                        code, MAX_RATE_BACKOFFS, e.waitMs() / 1000);
                    pauseForRecovery(e.getMessage(), e.waitMs());
                    wm.save(watermarkFile);
                    phase.status = "paused";
                    saveProgress(progress);
                    return;
                } catch (Exception e) {
                    phase.errors.add(code + "@" + w + ": " + e.getMessage());
                    consecutiveErrors++;
                    LOG.warn("[deep] {} window {} failed: {} (consecutive {})",
                        code, w, e.getMessage(), consecutiveErrors);
                    if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                        LOG.error("[deep] 连续失败 {} 次，暂停深补（水位线已保存，{}s 后自动续跑）",
                            consecutiveErrors, pauseRecoveryDelayMs / 1000);
                        pauseForRecovery("深补连续失败 " + consecutiveErrors + " 次");
                        wm.save(watermarkFile);
                        phase.status = "running";
                        saveProgress(progress);
                        return;
                    }
                }
                sleep(apiDelayMs);
            }
            if (chunk.index() < chunks.size() && chunkRest > 0) {
                if (!awaitCancellable(chunkRest)) {
                    phase.status = "cancelled";
                    wm.save(watermarkFile);
                    saveProgress(progress);
                    return;
                }
            }
            }
            // 窗口收尾：水位线落盘；推进「已完全覆盖到 since」的代码计数
            wm.save(watermarkFile);
            phase.completed = countFullyCovered(wm, allCodes, phase);
            saveProgress(progress);
            LOG.info("[deep] kline window {}/{} {} done: {} 段，累计完全覆盖 {}/{} 只",
                windowIndex, windows.size(), w, doneHere, phase.completed, allCodes.size());
        }
        phase.status = cancelled ? "cancelled" : "done";
        if (!cancelled) progress.stage = "done";
        saveProgress(progress);
        LOG.info("[deep] === kline deep done: {}/{} 只覆盖到 {}（源端无此段 {} 只）===",
            phase.completed, allCodes.size(), sinceDate, wm.exceptions().size());
    }

    /** 分片（纯函数，可测）：按 chunkSize 切成连续片，保留片序号。 */
    record CodeChunk(int index, int total, List<String> codes) {}

    static List<CodeChunk> chunkCodes(List<String> codes, int size) {
        if (codes == null || codes.isEmpty()) return List.of();
        int s = Math.max(1, size);
        var out = new ArrayList<CodeChunk>();
        int total = (codes.size() + s - 1) / s;
        for (int i = 0; i < codes.size(); i += s) {
            out.add(new CodeChunk(out.size() + 1, total,
                List.copyOf(codes.subList(i, Math.min(i + s, codes.size())))));
        }
        return out;
    }

    /**
     * nightOnly：允许窗口（22:00–07:00 CN）返回 0；白天返回距下一个 22:00 的毫秒数。
     * 纯函数（可测）。
     */
    static long nightPauseDelayMs(java.time.LocalDateTime now) {
        int hour = now.getHour();
        if (hour >= 22 || hour < 7) return 0;
        var next = now.toLocalDate().atTime(22, 0);
        return java.time.Duration.between(now, next).toMillis();
    }

    /** 取数口（测试注入；默认直连真客户端）。 */
    interface BarFetch {
        List<KLineBar> fetch(String code, LocalDate from, LocalDate to) throws Exception;
    }

    private volatile BarFetch tencentFetch = this::fetchTencentDefault;
    private volatile BarFetch eastmoneyFetch = this::fetchEastmoneyDefault;

    private List<KLineBar> fetchTencentDefault(String code, LocalDate from, LocalDate to)
            throws Exception {
        return tencentKLineClient == null ? List.of()
            : tencentKLineClient.fetchDay(code, from, to);
    }

    private List<KLineBar> fetchEastmoneyDefault(String code, LocalDate from, LocalDate to)
            throws Exception {
        return eastmoneyKLineClient == null ? List.of()
            : eastmoneyKLineClient.fetchDay(code, from, to);
    }

    /** 测试接缝：替换腾讯/东财取数口（不碰网络）。 */
    void setFetchersForTests(BarFetch tencent, BarFetch eastmoney) {
        if (tencent != null) this.tencentFetch = tencent;
        if (eastmoney != null) this.eastmoneyFetch = eastmoney;
    }

    /**
     * 深源取数（窗口/探针共用）：腾讯可用走腾讯；腾讯冷却/禁用走东财；
     * 都不可用抛 {@link NoSourceAvailableException}（立即暂停，不走退避）；北交所抛
     * {@link SourceRejectedException}（东财不支持，不推进水位线）。
     */
    List<KLineBar> fetchDeepBars(String code, LocalDate from, LocalDate to) throws Exception {
        var route = route(from);
        if (!route.usable()) {
            throw new NoSourceAvailableException("暂无可用深源（腾讯/东财/TickFlow 都不可用）");
        }
        if (route.source() == KLineSourceRouter.Source.TICKFLOW) {
            noteSource("tickflow", route.reason() != null ? route.reason() : "腾讯与东财都不可用");
            return tickflowBars(code, from, to);
        }
        if (route.source() == KLineSourceRouter.Source.EASTMONEY) {
            noteSource("eastmoney", "腾讯" + (com.jujin.harness.market.collect.CollectSettings.tencentDisabled()
                ? "已禁用" : "冷却中"));
            if (!com.jujin.harness.market.client.EastmoneyKLineClient.supports(code)) {
                throw new SourceRejectedException("eastmoney-unsupported-market");
            }
            return eastmoneyFetch.fetch(code, from, to);
        }
        noteSource("tencent", null);
        // 北交所：腾讯只回最新 1 根（2026-11-21 实测 bj920021 请求 2019 起仍只 1 根），不是深源。
        // 东财/TickFlow 的北交所路径同样未验证/不支持 → 明确拒绝，不推进水位线。
        if (!KLineSourceRouter.supportsMarket("tencent", code)) {
            throw new SourceRejectedException("tencent-unsupported-market");
        }
        if (tencentBlocked.getAsBoolean()) {
            noteTencentRateLimit();
            throw new RateLimitedException("Tencent rate-limited（等待冷却）");
        }
        java.util.List<KLineBar> bars;
        try {
            bars = tencentFetch.fetch(code, from, to);
        } catch (RateLimitedException e) {
            noteTencentRateLimit();
            throw e;
        } catch (Exception e) {
            noteTencentProbeFailure(e.getMessage() != null ? e.getMessage()
                : e.getClass().getSimpleName());
            throw e;
        }
        if ((bars == null || bars.isEmpty()) && tencentBlocked.getAsBoolean()) {
            // 只有"实际走的是腾讯且被限流"的空页才算限流；东财的空页是真实的源端无此段
            noteTencentRateLimit();
            throw new RateLimitedException("Tencent rate-limited（空页，等待重试）");
        }
        noteTencentSuccess();
        return bars;
    }

    /** 播种结果：已完全覆盖到 since 的代码数 + 仍需补的代码数。 */
    /** 播种结果：已覆盖 / 待探针（上市前未知）/ 待补（库中无数据）。 */
    record SeedResult(int covered, int probe, int pending) {}

    /** 待探针的代码：库里有数据，但最早日晚于 since —— 是「上市晚」还是「本地不全」未知。 */
    record Probe(String code, LocalDate earliest) {}

    /**
     * 纯函数（可测）：库中已有最早日期 → 水位线播种值；null = 库中无数据（要全补）。
     *
     * <p>已有数据<b>早于或等于</b> since → 播到 since（整段都在库里，一个请求都不用发）；
     * 晚于 since → 只能播到它自己，更老的窗口仍要补（绝不打折跳过中间段）。
     */
    static LocalDate seedValue(LocalDate earliest, LocalDate since) {
        if (earliest == null || since == null) return null;
        if (!earliest.isAfter(since)) return since;
        // 一个交易日的容差：since 本身非交易日、且 earliest 是其后的首个交易日 → 视为覆盖到 since
        if (com.jujin.harness.market.TradingCalendar.isTradingDay(
                since, com.jujin.harness.market.Market.CN)) {
            return earliest;   // since 是交易日 → 从次日才有数据就是真缺口
        }
        return earliest.equals(BackfillWatermark.firstTradingDayAfter(since).orElse(null))
            ? since : earliest;
    }

    /**
     * 水位线播种：用库中已有覆盖填水位线，只为<b>尚未覆盖</b>的代码播（幂等，不破坏续跑）。
     *
     * <p>为什么必须有：库里有 2019-12 起全市场数据时，{@code since=2023-01-01} 的深补
     * 会把 5533 只全部重拉，40 秒后撞限流——纯浪费。每只一次 {@code earliestDate}
     * 查询，5533 只秒级，不做全表扫描。
     */
    private SeedResult seedWatermarks(BackfillWatermark wm, String topic, List<String> codes,
                                      java.util.function.Function<String, Optional<LocalDate>> earliestOf,
                                      java.util.List<Probe> probes) {
        int covered = 0;
        int probe = 0;
        int pending = 0;
        for (String code : codes) {
            if (!wm.coversTo(topic, code, sinceDate)) {
                LocalDate earliest = earliestOf.apply(code).orElse(null);
                LocalDate seed = seedValue(earliest, sinceDate);
                if (seed != null) wm.markCovered(topic, code, seed);
                // 有**真缺口**（起点晚于 since 且不是首个交易日容差）才挂探针；
                // 否则 seed 已播到 since，探针纯属浪费
                if (seed != null && seed.isAfter(sinceDate)) {
                    probes.add(new Probe(code, earliest));
                }
            }
            if (wm.coversTo(topic, code, sinceDate)) covered++;
            else if (probes.stream().anyMatch(p -> p.code().equals(code))) probe++;
            else pending++;
        }
        return new SeedResult(covered, probe, pending);
    }

    /**
     * 纯函数（可测）：探针要打的段 = {@code [since, earliest-1]}，按 640 根窗口切分。
     * 空列表表示不需要探针（库中数据已覆盖到 since）。
     */
    static java.util.List<BackfillWindow.Window> probeWindows(LocalDate since, LocalDate earliest,
                                                             java.util.function.Predicate<LocalDate> isTradingDay) {
        if (since == null || earliest == null || !earliest.isAfter(since)) return java.util.List.of();
        return BackfillWindow.split(since, earliest.minusDays(1),
            TencentKLineClient.PAGE_SIZE, isTradingDay);
    }

    /** 单窗抓取（可注入以便单测）。 */
    interface WindowFetcher {
        java.util.List<KLineBar> fetch(String code, LocalDate from, LocalDate to) throws Exception;
    }

    /**
     * 上市前探针：对「库里有数据但最早日 > since」的代码，只在缺口 {@code [since, earliest)}
     * 上打 1–2 次请求，问源端「更老那段到底有没有」。
     *
     * <p>0 根 = 上市晚/源端无此段 → 直接播到 since 并记 exception（零重复请求）；
     * 有数据 = 是真缺口 → 正常写入（水位线由随后的窗口循环推进）。
     *
     * @return 探出「上市前无数据」的代码数
     */
    int probeListedLate(BackfillWatermark wm, java.util.List<Probe> probes,
                        java.util.function.Predicate<LocalDate> trading, WindowFetcher fetcher,
                        PhaseProgress phase) {
        return probeListedLate(wm, probes, trading, fetcher, phase, this::ingestProbeBars);
    }

    /** 探针写入出口（单测注入 no-op）。 */
    void ingestProbeBars(String code, java.util.List<KLineBar> bars) {
        var merged = KLineIngestService.mergeAmounts(bars,
            klineStore.amountMap(code, Market.CN, KLineStore.Period.DAILY));
        var res = ingestService().ingestNormalized(code, merged,
            new KLineIngestService.Options(false, false, false, false), sourceSpecForWrite());
        normalizerRejected += res.rejected();
    }

    int probeListedLate(BackfillWatermark wm, java.util.List<Probe> probes,
                        java.util.function.Predicate<LocalDate> trading, WindowFetcher fetcher,
                        PhaseProgress phase,
                        java.util.function.BiConsumer<String, java.util.List<KLineBar>> writer) {
        return probeListedLate(wm, probes, trading, fetcher, phase, writer, null);
    }

    /** 带进度上报的探针实现（每处理完一只 +1，节流落盘）。 */
    int probeListedLate(BackfillWatermark wm, java.util.List<Probe> probes,
                        java.util.function.Predicate<LocalDate> trading, WindowFetcher fetcher,
                        PhaseProgress phase,
                        java.util.function.BiConsumer<String, java.util.List<KLineBar>> writer,
                        BackfillProgress progress) {
        int allEmpty = 0;
        int consecutiveErrors = 0;
        for (var p : probes) {
            noteProbeProcessed(progress);
            if (cancelled) return allEmpty;
            if (deepPaused) {
                LOG.info("[deep] 上一阶段已暂停，本轮不再继续（可续跑）");
                return allEmpty;
            }
            if (wm.coversTo(BackfillWatermark.TOPIC_KLINE, p.code(), sinceDate)) continue;
            var windows = probeWindows(sinceDate, p.earliest(), trading);
            if (windows.isEmpty()) continue;
            var gateNow = gate;
            if (gateNow != null) gateNow.awaitGo();
            boolean[] anyBarsHolder = {false};
            try {
                // 限流：等冷却后重试整只探针（不算失败；重试写入是 upsert，重复无害）。
                // 源由 fetcher（fetchDeepBars）决定：腾讯封控 → 东财；**这里不再前置判断
                // tencentBlocked**——否则腾讯一被封，探针永远走不到东财（实测 12:39 全量现场）。
                withRateWait("probe:" + p.code(), () -> {
                    for (var w : windows) {
                        var bars = fetcher.fetch(p.code(), w.from(), w.to());
                        if (bars != null && !bars.isEmpty()) {
                            anyBarsHolder[0] = true;
                            writer.accept(p.code(), bars);
                        }
                    }
                    return null;
                });
            } catch (SourceRejectedException e) {
                phase.sourceRejected++;
                LOG.warn("[deep] 探针 {} 备源拒绝（source_rejected）：{}", p.code(), e.getMessage());
                continue;
            } catch (BackfillCancelledException e) {
                LOG.info("[deep] 取消：{}", e.getMessage());
                phase.status = "cancelled";
                return allEmpty;
            } catch (NoSourceAvailableException e) {
                LOG.warn("[deep] 探针 {} 无可用深源 → 暂停（{}）", p.code(), e.getMessage());
                pauseForRecovery("无可用深源（腾讯封控/东财不可用）");
                phase.status = "paused";
                return allEmpty;
            } catch (RateLimitPauseException e) {
                LOG.warn("[deep] 探针 {} 限流退避 {} 次仍被限流 → 暂停 {}s 后自动续跑",
                    p.code(), MAX_RATE_BACKOFFS, e.waitMs() / 1000);
                pauseForRecovery(e.getMessage(), e.waitMs());
                phase.status = "paused";
                return allEmpty;
            } catch (Exception e) {
                phase.errors.add(p.code() + "@probe: " + e.getMessage());
                LOG.warn("[deep] {} 上市前探针失败: {}（下次续跑重试）", p.code(), e.getMessage());
                if (++consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    // 真失败（非限流）连续太多次：暂停，到点自动续跑
                    LOG.error("[deep] 连续失败 {} 次，暂停深补（水位线已保存，{}s 后自动续跑）",
                        consecutiveErrors, pauseRecoveryDelayMs / 1000);
                    pauseForRecovery("上市前探针连续失败 " + consecutiveErrors + " 次");
                    return allEmpty;
                }
                continue;   // 不推进水位线：下次再探
            }
            consecutiveErrors = 0;
            boolean anyBars = anyBarsHolder[0];
            if (!anyBars) {
                wm.markSegmentMissing(BackfillWatermark.TOPIC_KLINE, p.code(),
                    new BackfillWindow.Window(sinceDate, p.earliest()));
                LOG.info("[deep] {} 上市前无数据 [{},{}) — 播种为已覆盖", p.code(), sinceDate, p.earliest());
                allEmpty++;
            }
            if (!awaitCancellable(apiDelayMs)) {
                phase.status = "cancelled";
                return allEmpty;
            }
        }
        return allEmpty;
    }

    /** 已完全覆盖到 since 的代码数（并同步 doneCodes，供断点续跑跳过）。 */
    private int countFullyCovered(BackfillWatermark wm, List<String> allCodes, PhaseProgress phase) {
        int done = 0;
        for (String code : allCodes) {
            if (wm.coversTo(BackfillWatermark.TOPIC_KLINE, code, sinceDate)) {
                done++;
                phase.doneCodes.add(code);
            }
        }
        return done;
    }

    /**
     * 拉并写入一个窗口的日线，返回写入行数（0 = 源端无此段）。
     *
     * <p><b>QFQ 存量代码不走分窗</b>：{@code ingestRaw} 在 hasQfq 时会先删三周期再写，
     * 逐窗写会把历史截断成最近一窗。这类代码一次性走全史回填（顺带完成 qfq→raw 切换），
     * 成功后水位线直接推到 since。
     */
    private int deepenKLineWindow(String code, BackfillWindow.Window w) throws Exception {
        // 选源：腾讯可用 → 腾讯；腾讯冷却/禁用 → 东财；都不可用 → 交给上层退避等待
        var route = route(w.from());
        if (!route.usable()) {
            throw new NoSourceAvailableException("暂无可用深源（腾讯/东财/TickFlow 都不可用）");
        }
        if (route.source() == KLineSourceRouter.Source.TICKFLOW) {
            noteSource("tickflow", route.reason() != null ? route.reason() : "腾讯与东财都不可用");
            if (hasQfqBasis(code)) return deepenQfqViaTickflow(code);
            return deepenWindowViaTickflow(code, w);
        }
        if (route.source() == KLineSourceRouter.Source.EASTMONEY) {
            noteSource("eastmoney", route.reason() != null ? route.reason()
                : "腾讯" + (com.jujin.harness.market.collect.CollectSettings.tencentDisabled()
                    ? "已禁用" : "冷却中"));
            if (hasQfqBasis(code)) return deepenQfqViaEastmoney(code);
            return deepenWindowViaEastmoney(code, w);
        }
        noteSource("tencent", null);
        if (hasQfqBasis(code)) {
            backfillKLineDaily(code);   // 全史切换（内部从地板拉），一次到位
            int count = klineStore.recordCount(code, Market.CN, KLineStore.Period.DAILY);
            if (count == 0 && tencentBlocked.getAsBoolean()) {
                noteTencentRateLimit();
                throw new RateLimitedException("Tencent rate-limited（QFQ 全史未取到数据）");
            }
            if (count > 0) noteTencentSuccess();
            return count > 0 ? 1 : 0;
        }
        java.util.List<KLineBar> bars;
        try {
            bars = tencentFetch.fetch(code, w.from(), w.to());
        } catch (RateLimitedException e) {
            noteTencentRateLimit();
            throw e;
        } catch (Exception e) {
            noteTencentProbeFailure(e.getMessage() != null ? e.getMessage()
                : e.getClass().getSimpleName());
            throw e;
        }
        if ((bars == null || bars.isEmpty()) && tencentBlocked.getAsBoolean()) {
            // 请求期间被限流 → 空页不代表源端没有该段；重试，别推进水位线
            noteTencentRateLimit();
            throw new RateLimitedException("Tencent rate-limited（空页，等待重试）");
        }
        noteTencentSuccess();
        if (bars == null || bars.isEmpty()) return 0;
        return ingestDeepBars(code, bars, com.jujin.harness.market.normalize.Sources.TENCENT);
    }

    /**
     * TickFlow 补一个窗口（raw 口径）：拉最近 2000 根后按窗口过滤；切源同样先过锚点校验。
     */
    private int deepenWindowViaTickflow(String code, BackfillWindow.Window w) throws Exception {
        // 先确保缓存已拉取（顺便拿到历史起点）
        var bars = tickflowBars(code, w.from(), w.to());
        LocalDate first = tickflowFirstDate(code);
        if (first == null || w.to().isBefore(first)) {
            // 窗口整段早于 TickFlow 能回溯的起点（2000 根 ≈2019-01-18）→ 深度不足，
            // 不是"源端无此段"：不推进水位线
            throw new SourceRejectedException("tickflow-depth-insufficient(first=" + first + ")");
        }
        if (bars.isEmpty()) return 0;   // 200 + 有效 data 且窗口内为空 = 源端确无此段
        var verdict = AnchorValidator.validate(
            klineStore.query(code, Market.CN, w.from().minusDays(60), w.to(),
                KLineStore.ADJUST_NONE), bars);
        if (!verdict.ok()) {
            throw new SourceRejectedException("tickflow-anchor:" + verdict.reason());
        }
        int written = ingestDeepBars(code, bars, com.jujin.harness.market.normalize.Sources.TICKFLOW);
        if (w.from().isBefore(first)) {
            // 窗口起点早于 TickFlow 起点：只有 [first, to] 是真数据，写入但**不推进水位线**
            // （否则会把 2019-01-18 之前当成"已覆盖"）；下一轮换源再补前半段
            throw new SourceRejectedException("tickflow-depth-insufficient(first=" + first
                + ", partial-ingested)");
        }
        return written;
    }

    /** QFQ 存量代码在腾讯不可用时改走 TickFlow 全史 raw。 */
    private int deepenQfqViaTickflow(String code) throws Exception {
        var from = com.jujin.harness.market.collect.CollectSettings.klineEarliest();
        var bars = tickflowBars(code, from, com.jujin.harness.market.TimeUtils.nowCn());
        if (bars.isEmpty()) return 0;
        guardFullReplace(code, bars);
        LocalDate first = tickflowFirstDate(code);
        int written = ingestDeepBars(code, bars, com.jujin.harness.market.normalize.Sources.TICKFLOW);
        int count = klineStore.recordCount(code, Market.CN, KLineStore.Period.DAILY);
        if (first != null && from.isBefore(first)) {
            throw new SourceRejectedException("tickflow-depth-insufficient(first=" + first
                + ", partial-ingested)");
        }
        return count > 0 ? Math.max(written, 1) : 0;
    }

    /**
     * 东财补一个窗口（raw 口径）。
     *
     * <p><b>口径安全</b>：切源后先用 {@link AnchorValidator} 在库内重叠区（默认最近 ~60 自然日）
     * 校验价格与量纲——东财 fqt=0 实测与库内 NONE 一致（价 1562/1559…、量 27092 手），
     * 校验不过说明该码基线不同（送转/旧口径），**跳过并记 source_rejected**，绝不污染锚点链。
     */
    private int deepenWindowViaEastmoney(String code, BackfillWindow.Window w) throws Exception {
        if (!com.jujin.harness.market.client.EastmoneyKLineClient.supports(code)) {
            throw new SourceRejectedException("eastmoney-unsupported-market");
        }
        var bars = eastmoneyFetch.fetch(code, w.from(), w.to());
        if (bars == null || bars.isEmpty()) {
            if (!eastmoneyUsable()) {
                throw new NoSourceAvailableException("东财不可用（空响应）");
            }
            return 0;   // 源端确无此段
        }
        var verdict = AnchorValidator.validate(
            klineStore.query(code, Market.CN, w.from().minusDays(60), w.to(),
                KLineStore.ADJUST_NONE), bars);
        if (!verdict.ok()) {
            throw new SourceRejectedException("eastmoney-anchor:" + verdict.reason());
        }
        return ingestDeepBars(code, bars, com.jujin.harness.market.normalize.Sources.EASTMONEY);
    }

    /** TickFlow 符号（600519.SH）；北交所先不支持。 */
    private String tickflowSymbol(String code) {
        if ("bj".equals(com.jujin.harness.market.TickerNormalizer.marketPrefix(code))) {
            throw new SourceRejectedException("tickflow-unsupported-market");
        }
        return com.jujin.harness.market.TickerNormalizer.toTickFlow(
            code, Market.CN);
    }

    /**
     * TickFlow 取 [from,to]（它只支持"最近 N 根"，单码一次/任务；拉回来按区间过滤）。
     * 返回的 bar 可能从 {@code all.get(0).date()} 才开始（2000 根上限 ≈2019-01-18）。
     */
    private List<KLineBar> tickflowBars(String code, LocalDate from, LocalDate to) throws Exception {
        List<KLineBar> all = tickflowCache.get(code);
        if (all == null) {
            all = tickFlow.fetchDeep(tickflowSymbol(code));
            tickflowCache.put(code, all);
        }
        var out = new java.util.ArrayList<KLineBar>();
        for (var b : all) {
            if (b.date() != null && !b.date().isAfter(to) && !b.date().isBefore(from)) out.add(b);
        }
        return out;
    }

    /** TickFlow 历史起点（缓存里第一根）；null = 还没拉过。 */
    private LocalDate tickflowFirstDate(String code) {
        var all = tickflowCache.get(code);
        return all == null || all.isEmpty() ? null : all.get(0).date();
    }

    /** QFQ 存量代码在腾讯不可用时改走东财**全史** raw（ingestRaw 会删三周期并完成 qfq→raw 切换）。 */
    private int deepenQfqViaEastmoney(String code) throws Exception {
        if (!com.jujin.harness.market.client.EastmoneyKLineClient.supports(code)) {
            throw new SourceRejectedException("eastmoney-unsupported-market");
        }
        var from = com.jujin.harness.market.collect.CollectSettings.klineEarliest();
        var bars = eastmoneyFetch.fetch(code, from, com.jujin.harness.market.TimeUtils.nowCn());
        if (bars == null || bars.isEmpty()) {
            if (!eastmoneyUsable()) {
                throw new NoSourceAvailableException("东财不可用（QFQ 全史空响应）");
            }
            return 0;
        }
        guardFullReplace(code, bars);
        int written = ingestDeepBars(code, bars,
            com.jujin.harness.market.normalize.Sources.EASTMONEY);
        int count = klineStore.recordCount(code, Market.CN, KLineStore.Period.DAILY);
        return count > 0 ? Math.max(written, 1) : 0;
    }

    /** 深补写入（upsert 语义：本窗只写本窗，绝不动其它窗口的数据；入市统一过 normalizer）。 */
    private int ingestDeepBars(String code, java.util.List<KLineBar> bars,
                               com.jujin.harness.market.normalize.SourceSpec spec) {
        var merged = KLineIngestService.mergeAmounts(bars,
            klineStore.amountMap(code, Market.CN, KLineStore.Period.DAILY));
        var res = ingestService().ingestNormalized(code, merged,
            new KLineIngestService.Options(false, false, false, false), spec);
        normalizerRejected += res.rejected();
        return res.written();
    }

    /** 基本面深补：季报不对应 640 根窗口，整段一次做完，水位线记到 since。 */
    private void runDeepFundamentals(BackfillProgress progress, PhaseProgress phase,
                                     List<String> allCodes) {
        var watermarkFile = BackfillWatermark.fileFor(backfillDir, sinceDate);
        var wm = BackfillWatermark.load(watermarkFile, sinceDate);

        // 同 kline：库中已有季报就是"已覆盖"，不再向源端重拉
        var seed = seedWatermarks(wm, BackfillWatermark.TOPIC_FUNDAMENTALS, allCodes,
            code -> finDataStore != null ? finDataStore.earliestDate(code) : Optional.empty(),
            new ArrayList<>());   // 基本面不做上市前探针（季报段不对应窗口）
        LOG.info("[deep] fundamentals 播种：已覆盖 {} 只（库中已有），待补 {} 只",
            seed.covered(), seed.pending());
        if (seed.pending() == 0) {
            phase.completed = allCodes.size();
            phase.doneCodes.addAll(allCodes);
            phase.status = "done";
            wm.save(watermarkFile);
            saveProgress(progress);
            LOG.info("=== [deep] fundamentals done: {}/{} 已覆盖到 {}（无需请求）===",
                phase.completed, allCodes.size(), sinceDate);
            return;
        }

        int consecutiveErrors = 0;
        for (String code : allCodes) {
            if (cancelled) { phase.status = "cancelled"; wm.save(watermarkFile); saveProgress(progress); return; }
            if (phase.doneCodes.contains(code)) continue;
            if (wm.coversTo(BackfillWatermark.TOPIC_FUNDAMENTALS, code, sinceDate)) continue;
            var gateNow = gate;
            if (gateNow != null) gateNow.awaitGo();
            try {
                backfillFundamentals(code);
                wm.markCovered(BackfillWatermark.TOPIC_FUNDAMENTALS, code, sinceDate);
                phase.completed++;
                phase.doneCodes.add(code);
                consecutiveErrors = 0;
            } catch (Exception e) {
                phase.errors.add(code + ": " + e.getMessage());
                consecutiveErrors++;
                if (consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    LOG.error("[deep] fundamentals 连续失败 {} 次，暂停（可续跑）", consecutiveErrors);
                    pauseForRecovery("fundamentals 连续失败 " + consecutiveErrors + " 次");
                    break;
                }
            }
            if (phase.completed % 100 == 0) {
                wm.save(watermarkFile);
                saveProgress(progress);
                LOG.info("  [deep fundamentals] {}/{}", phase.completed, allCodes.size());
            }
            sleep(PUBLISH_DATE_DELAY_MS);
        }
        wm.save(watermarkFile);
        phase.status = cancelled ? "cancelled" : "done";
        saveProgress(progress);
        LOG.info("=== [deep] fundamentals done: {}/{} ===", phase.completed, allCodes.size());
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
            // 基本面链路包含“读最新报告期 + 写版本表”；SQLite 禁止跨线程事务，
            // 并发会导致 Another thread holds an active transaction。基本面强制串行。
            runPublishDatePhase(progress, phase, allCodes, runner, label, 1);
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
            var gateNow = gate;
            if (gateNow != null) gateNow.awaitGo();
            if (cancelled) { phase.status = "cancelled"; saveProgress(progress); return; }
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
                                     List<String> allCodes, PhaseRunner runner, String label,
                                     int concurrency) {
        phase.status = "running";
        phase.total = allCodes.size();
        saveProgress(progress);
        var permits = new Semaphore(Math.max(1, concurrency));
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<?>>();
            for (String code : allCodes) {
                if (phase.doneCodes.contains(code)) continue;
                futures.add(executor.submit(() -> {
                    if (cancelled) return;
                    var gateNow = gate;
                    if (gateNow != null) gateNow.awaitGo();
                    if (cancelled) return;
                    try {
                        permits.acquire();
                        try {
                            if (cancelled) return;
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
        return klineStore.hasAdjust(code, Market.CN, KLineStore.Period.DAILY, KLineStore.ADJUST_QFQ);
    }

    private void backfillKLineDaily(String code) throws Exception {
        // 定向回填时先清掉该代码的坏行，避免源端不返回某个坏日期时脏数据永久残留。
        boolean hadInvalidBars = klineStore.deleteInvalidBars(
            code, Market.CN, KLineStore.Period.DAILY) > 0;
        var latest = klineStore.latestDate(code, Market.CN, KLineStore.Period.DAILY);
        boolean needsDeepen = false;
        if (sinceDate != null) {
            var earliest = klineStore.earliestDate(code, Market.CN, KLineStore.Period.DAILY);
            var count = klineStore.recordCount(code, Market.CN, KLineStore.Period.DAILY);
            // 检查新鲜度 + K线深度（因子引擎需要 ≥120 根且覆盖到 sinceDate）
            boolean fresh = latest.isPresent() && !latest.get().isBefore(com.jujin.harness.market.TimeUtils.nowCn().minusDays(1));
            boolean deep = earliest.isPresent() && !earliest.get().isAfter(sinceDate);
            if (!hadInvalidBars && fresh && deep && count >= MIN_DAILY_BARS_FOR_FACTORS) return;
            // 深度不足 → 需要深源。Sina 仅 500 根(~2年), 若先行写入会"假成功"
            // 短路掉更深的腾讯源 — 这正是全市场日线止步 2024-07 的根因。
            needsDeepen = !deep;
        } else {
            if (!hadInvalidBars && latest.isPresent()
                    && !latest.get().isBefore(com.jujin.harness.market.TimeUtils.nowCn().minusDays(1))) return;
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
                    klineStore.upsert(bars, code, Market.CN, KLineStore.Period.DAILY);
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
            var bars = hiThink.historical(code, DataCollector.klineHistorySince(),
                com.jujin.harness.market.TimeUtils.nowCn(), "none");
            if (bars == null || bars.isEmpty()) return false;
            var amounts = klineStore.amountMap(code, Market.CN, KLineStore.Period.DAILY);
            var merged = new ArrayList<KLineBar>(bars.size());
            for (var b : bars) {
                if (b.date() == null || b.open() == null || b.close() == null) continue;
                var amount = b.turnover() != null && b.turnover() > 0
                    ? BigDecimal.valueOf(b.turnover())
                    : BigDecimal.ZERO;
                var old = amounts.get(b.date());
                if (old != null && old.signum() > 0) amount = old;
                merged.add(new KLineStore.Bar(b.date(),
                    BigDecimal.valueOf(b.open()), BigDecimal.valueOf(b.high()),
                    BigDecimal.valueOf(b.low()), BigDecimal.valueOf(b.close()),
                    b.volume() != null ? b.volume().longValue() : 0L,
                    amount, KLineStore.ADJUST_NONE));
            }
            if (merged.isEmpty()) return false;
            // hithink 同样是全史 replace：必须与腾讯路径共用覆盖收缩/读失败守卫。
            guardFullReplace(code, merged);
            // 同花顺 volume/turnover 单位未核实（spec=UNKNOWN）→ 宁缺勿错，拒绝入市，
            // 继续走其它兜底（Sina/TickFlow/适配器链）
            var normalized = com.jujin.harness.market.normalize.BarNormalizer.normalize(
                code, com.jujin.harness.market.normalize.Sources.HITHINK, merged);
            normalizerRejected += normalized.rejected();
            if (normalized.bars().isEmpty()) {
                LOG.warn("hithink {} 口径未知（volume 单位未核实）→ 拒绝入市 {} 根，继续其它兜底",
                    code, normalized.rejected());
                return false;
            }
            merged = new ArrayList<>(normalized.bars());
            if (hasQfqBasis(code)) {
                // QFQ 存量：必须走统一 ingest 事务（先生成因子，再删三周期并派生），
                // 不能只 replace 日线——否则周/月线残留旧 QFQ，因子链也断。
                var res = ingestService().ingestNormalized(code, merged,
                    KLineIngestService.Options.backfill(),
                    com.jujin.harness.market.normalize.Sources.HITHINK);
                normalizerRejected += res.rejected();
                if (res.written() == 0) {
                    throw new IllegalStateException("hithink wrote 0 rows for " + code);
                }
            } else {
                if (klineStore.replace(merged, code, Market.CN, KLineStore.Period.DAILY,
                        KLineStore.ADJUST_NONE) == 0) {
                    throw new IllegalStateException("hithink wrote 0 rows for " + code);
                }
                PeriodKLineDeriver.derive(klineStore, code, DataCollector.klineHistorySince(),
                    com.jujin.harness.market.TimeUtils.nowCn());
                if (factorSyncService != null) {
                    List<KLineBar> rawForFactors = merged;
                    Thread.ofVirtual().name("factor-sync-hithink-" + code).start(
                        () -> factorSyncService.syncFromHithinkRatio(code, rawForFactors));
                }
            }
            LOG.info("hithink deepened {}: {} raw bars", code, merged.size());
            return true;
        } catch (CoverageShrinkException e) {
            throw e;
        } catch (Exception e) {
            LOG.debug("hithink K-line deepen failed for {}: {}", code, e.getMessage());
            return false;
        }
    }

    /**
     * 新浪 K 线 — 复用 {@link com.jujin.harness.market.client.SinaKLineClient}。
     *
     * <p>2026-11-15 去重：此前是裸 HTTP 的第二套实现，已漂移出两个缺陷——
     * (a) 绕过 1.5s 全局限速（新浪 burst ≥3 并发触发 ~10 分钟惩罚窗口）；
     * (b) 缺 688 量纲修正（科创板新浪 volume 与库内同为「股」，误 /100 差 100 倍）。
     * 且写入用 QFQ 而非事实层 NONE，与 V3 raw+factor 契约不符。现统一走客户端
     * + 锚点校验 + NONE 写入。
     */
    private boolean trySinaKLine(String code) {
        try {
            var latest = klineStore.latestDate(code, Market.CN, KLineStore.Period.DAILY);
            LocalDate from = latest.map(d -> d.minusDays(40))
                .orElse(com.jujin.harness.market.TimeUtils.nowCn().minusDays(180));
            var bars = sinaKLineClient.fetchDay(code, from, com.jujin.harness.market.TimeUtils.nowCn());
            if (bars == null || bars.isEmpty()) return false;
            // 锚点校验（有基准时）：重叠区 0.1% + 量纲，不过则留待主源
            if (latest.isPresent()) {
                var dbOverlap = klineStore.query(code, Market.CN, KLineStore.Period.DAILY,
                    from, latest.get());
                var verdict = AnchorValidator.validate(dbOverlap, bars);
                if (!verdict.ok()) {
                    LOG.warn("Sina backfill {}: 锚点校验不过（{}）— 跳过", code, verdict.reason());
                    return false;
                }
            }
            // 只写新增日期（bar 客户端返回 raw/NONE）
            var fresh = latest.isPresent()
                ? bars.stream().filter(b -> b.date().isAfter(latest.get())).toList()
                : bars;
            if (fresh.isEmpty()) return false;
            var amounts = klineStore.amountMap(code, Market.CN, KLineStore.Period.DAILY);
            int n = klineStore.upsert(fresh, code, Market.CN, KLineStore.Period.DAILY,
                KLineStore.ADJUST_NONE);
            return n > 0;
        } catch (Exception e) {
            LOG.debug("Sina K-line failed for {}: {}", code, e.getMessage());
            return false;
        }
    }

    /**
     * 腾讯 K 线 — 复用 {@link TencentKLineClient}（走 TencentRateLimiter 限流与熔断，
     * 与 DataCollector/MarketDataFacade 同源同口径）。qfq 无成交额，写入前与存量 amount 合并。
     */
    /**
     * 回填 replace 前的覆盖收缩判断：取数区间的任一端比存量窄 → 不允许整段重写。
     * 纯函数（包可见）便于跨平台/无网络回归。
     */
    static boolean wouldShrinkCoverage(LocalDate fetchedFirst, LocalDate fetchedLast,
                                       Optional<LocalDate> existingFirst,
                                       Optional<LocalDate> existingLast) {
        return (existingFirst.isPresent() && fetchedFirst.isAfter(existingFirst.get()))
            || (existingLast.isPresent() && fetchedLast.isBefore(existingLast.get()));
    }

    /** 全史整段替换的覆盖收缩守卫。读失败/收缩都 fail-closed，不允许继续 walk replace。 */
    public static final class CoverageShrinkException extends RuntimeException {
        CoverageShrinkException(String message) { super(message); }
    }

    /**
     * 所有整段替换路径写前统一调用。查询失败由 {@link KLineStore#coverageBounds}
     * 抛错，绝不把"读不到"当成"无存量"放行。
     */
    private void guardFullReplace(String code, List<KLineBar> bars) {
        if (bars == null || bars.isEmpty()) return;
        LocalDate fetchedFirst = null, fetchedLast = null;
        for (KLineBar b : bars) {
            if (b == null || b.date() == null) continue;
            if (fetchedFirst == null || b.date().isBefore(fetchedFirst)) fetchedFirst = b.date();
            if (fetchedLast == null || b.date().isAfter(fetchedLast)) fetchedLast = b.date();
        }
        if (fetchedFirst == null) return;
        var bounds = klineStore.coverageBounds(code, Market.CN, KLineStore.Period.DAILY);
        if (wouldShrinkCoverage(fetchedFirst, fetchedLast, bounds.earliest(), bounds.latest())) {
            throw new CoverageShrinkException("取数区间 " + fetchedFirst + "~" + fetchedLast
                + " 比存量 " + bounds.earliest().orElse(null) + "~" + bounds.latest().orElse(null)
                + " 更窄 — 拒绝 replace（" + code + "）");
        }
    }

    private boolean tryTencentKLine(String code) {
        if (TencentKLineClient.isBlocked()) return false;
        try {
            // V2: 腾讯 day(raw) + 复权因子表（与 DataCollector 同源同口径）
            var bars = tencentKLineClient.fetchDay(code, DataCollector.klineHistorySince(), com.jujin.harness.market.TimeUtils.nowCn());
            if (bars == null || bars.isEmpty()) return false;
            // 覆盖收缩保护：回填是 replace 语义（整段重写），读失败或窗口变窄都必须停止。
            guardFullReplace(code, bars);
            // qfq day 接口无成交额 → 与存量 amount 合并（保留旧值）
            var merged = KLineIngestService.mergeAmounts(bars,
                klineStore.amountMap(code, Market.CN, KLineStore.Period.DAILY));
            // 口径切换 + 整段重写（回填语义：replace + 0 行即失败），单事务见 KLineIngestService
            ingestService().ingestRaw(code, merged, KLineIngestService.Options.backfill());
            return true;
        } catch (CoverageShrinkException e) {
            throw e;
        } catch (Exception e) {
            LOG.debug("Tencent K-line failed for {}: {}", code, e.getMessage());
        }
        return false;
    }

    /** 懒建入库服务（回填语义：因子 sync 带 rawBars）。 */
    private KLineIngestService ingestService() {
        if (ingestService == null) {
            ingestService = new KLineIngestService(klineStore, new KLineIngestService.FactorSink() {
                @Override public void upsertRatioFactors(String code,
                        List<com.jujin.harness.market.store.AdjustmentFactorStore.Factor> fs) {
                    if (factorSyncService != null) factorSyncService.upsertFactors(code, Market.CN, fs);
                }
                @Override public void syncMissing(String code, List<KLineBar> rawBars) {
                    if (factorSyncService == null) return;
                    Thread.ofVirtual().name("factor-sync-" + code).start(
                        () -> factorSyncService.syncFromRatioIfMissing(code, rawBars));
                }
            });
        }
        return ingestService;
    }

    private void backfillKLineWeekly(String code) throws Exception {
        var latest = klineStore.latestDate(code, Market.CN, KLineStore.Period.WEEKLY);
        if (sinceDate != null) {
            var earliest = klineStore.earliestDate(code, Market.CN, KLineStore.Period.WEEKLY);
            if (latest.isPresent() && !latest.get().isBefore(com.jujin.harness.market.TimeUtils.nowCn().minusDays(7))
                && earliest.isPresent() && !earliest.get().isAfter(sinceDate)) return;
        } else {
            if (latest.isPresent() && !latest.get().isBefore(com.jujin.harness.market.TimeUtils.nowCn().minusDays(7))) return;
        }
        // 周线直接从本地日线派生，不调外部 API
        derivePeriodFromDaily(code, KLineStore.Period.WEEKLY);
    }

    private void backfillKLineMonthly(String code) throws Exception {
        var latest = klineStore.latestDate(code, Market.CN, KLineStore.Period.MONTHLY);
        if (sinceDate != null) {
            var earliest = klineStore.earliestDate(code, Market.CN, KLineStore.Period.MONTHLY);
            if (latest.isPresent() && !latest.get().isBefore(com.jujin.harness.market.TimeUtils.nowCn().minusDays(30))
                && earliest.isPresent() && !earliest.get().isAfter(sinceDate)) return;
        } else {
            if (latest.isPresent() && !latest.get().isBefore(com.jujin.harness.market.TimeUtils.nowCn().minusDays(30))) return;
        }
        // 月线直接从本地日线派生，不调外部 API
        derivePeriodFromDaily(code, KLineStore.Period.MONTHLY);
    }

    /** 从日线派生周线/月线（单一真源 = 日线，见 {@link PeriodKLineDeriver}）。覆盖该股全部日线历史。 */
    private void derivePeriodFromDaily(String code, KLineStore.Period period) throws Exception {
        var earliest = klineStore.earliestDate(code, Market.CN, KLineStore.Period.DAILY);
        if (earliest.isEmpty()) return;
        PeriodKLineDeriver.derive(klineStore, code, earliest.get(), com.jujin.harness.market.TimeUtils.nowCn());
    }

    private void backfillFundamentals(String code) throws Exception {
        if (sinceDate != null) {
            var earliest = finDataStore.earliestDate(code);
            // 检查基本面深度：需要覆盖到 sinceDate 且至少有 2 年数据（YoY 增长需同比2期）
            if (earliest.isPresent() && !earliest.get().isAfter(sinceDate)) {
                var lines = finDataStore.queryHistory(code, com.jujin.harness.market.TimeUtils.nowCn(), 90, 16);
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
            // 不含 since 的常规补数也要检查最新报告期，不能只看公告日期是否齐全：
            // 旧逻辑在“历史行都有 pub_date、但最新季报未采到”时直接 return，造成
            // 回填显示完成但对最新财报没有写入。
            var latest = finDataStore.latestReportDate(code);
            var expected = expectedLatestReportDate(com.jujin.harness.market.TimeUtils.nowCn());
            if (latest.isPresent() && !latest.get().isBefore(expected)
                    && !hasFundamentalGap(code)) {
                patchPublishDates(code);
                if (finDataStore.missingPublishDateCount(code) == 0) return;
            }
        }
        dataFeed.collect(DataTopic.FINANCIALS, code, Market.CN);
    }

    /** 按 A 股法定披露截止日估算当前应已可得的最新报告期（用于常规补数判新鲜）。 */
    static LocalDate expectedLatestReportDate(LocalDate today) {
        int year = today.getYear();
        int month = today.getMonthValue();
        if (month >= 11) return LocalDate.of(year, 9, 30); // 三季报（10/31 截止）
        if (month >= 9) return LocalDate.of(year, 6, 30);  // 中报（8/31 截止）
        if (month >= 5) return LocalDate.of(year, 3, 31);  // 一季报（4/30 截止）
        return LocalDate.of(year - 1, 9, 30);              // 年报未截止前，上一年三季报
    }

    /** 本地已有报告期是否缺季（按上市日/首份报告之后的季度边界判断）。 */
    private boolean hasFundamentalGap(String code) {
        try {
            var first = finDataStore.earliestDate(code);
            var last = finDataStore.latestReportDate(code);
            if (first.isEmpty() || last.isEmpty()) return true;
            var listed = klineStore.earliestDate(code, Market.CN,
                com.jujin.harness.market.store.KLineStore.Period.DAILY);
            var effective = listed.isPresent() && listed.get().isAfter(first.get())
                ? listed.get() : first.get();
            int expected = quartersBetween(effective, last.get());
            return finDataStore.count(code) < expected;
        } catch (Exception e) {
            return true;
        }
    }

    static int quartersBetween(LocalDate from, LocalDate to) {
        if (from == null || to == null || to.isBefore(from)) return 0;
        return (int) (java.time.temporal.ChronoUnit.MONTHS.between(
            from.withDayOfMonth(1), to.withDayOfMonth(1)) / 3) + 1;
    }

    private void patchPublishDates(String code) throws IOException, InterruptedException {
        var dates = fundamentalsClient.fetchPublishDates(code);
        if (!dates.isEmpty()) finDataStore.patchPublishDates(code, dates);
    }

    private void backfillNews(String code) throws Exception {
        if (sinceDate != null) {
            var latest = newsCache.latestDate(code);
            var earliest = newsCache.earliestDate(code);
            if (latest.isPresent() && !latest.get().isBefore(com.jujin.harness.market.TimeUtils.nowCn().minusDays(1))
                && earliest.isPresent() && !earliest.get().isAfter(sinceDate)) return;
        } else {
            var latest = newsCache.latestDate(code);
            if (latest.isPresent() && !latest.get().isBefore(com.jujin.harness.market.TimeUtils.nowCn().minusDays(1))) return;
        }
        dataFeed.collect(DataTopic.NEWS, code, Market.CN);
    }

    private void backfillFundFlow(String code) throws Exception {
        // 只用本地价量推导，跳过 East Money push2（被墙）
        try {
            var bars = klineStore.query(code, Market.CN, KLineStore.Period.DAILY,
                com.jujin.harness.market.TimeUtils.nowCn().minusDays(26), com.jujin.harness.market.TimeUtils.nowCn());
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
            fundFlowCache.append(code, text, com.jujin.harness.market.TimeUtils.nowCn());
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
                announcementsCache.append(code, list, com.jujin.harness.market.TimeUtils.nowCn());
        } catch (Exception e) {
            LOG.debug("Cninfo fetch failed for {}: {}", code, e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 进度持久化
    // ═══════════════════════════════════════════════════════════════

    private synchronized void saveProgress(BackfillProgress progress) {
        // 暂停时间点落到 progress.json：进程重启后据此判断是否该自动续跑
        progress.pausedUntil = pausedUntilMs > 0 ? pausedUntilIso() : null;
        try {
            Files.createDirectories(progressFile.getParent());
            com.jujin.harness.kernel.AtomicWrite.write(progressFile, JsonUtils.toJson(progress.toJson()));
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
        /** 深补阶段：seeding | probing | windows | done（completed 只在窗口收尾更新，
         *  探针阶段要看 probesDone，否则 5533 只的探针期显示 completed=1/5533 像卡死）。 */
        public String stage;
        /** 暂停的自动续跑时间点（ISO；null = 无暂停）。重启后据此恢复。 */
        public String pausedUntil;
        /** 本次任务显式请求的阶段；空 = 未显式限制（全部阶段）。 */
        public Set<String> requestedPhases = new LinkedHashSet<>();
        /** 探针实时进度（每处理完一只 +1；节流落盘）。 */
        public int probesDone;
        public int probesTotal;
        /** 当前窗口序号/总数（窗口阶段）。 */
        public int windowIndex;
        public int windowTotal;
        public Map<String, PhaseProgress> phases = new LinkedHashMap<>();

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("status", status);
            m.put("startedAt", startedAt);
            m.put("completedAt", completedAt);
            if (sinceDate != null) m.put("sinceDate", sinceDate);
            if (!requestedPhases.isEmpty()) m.put("requestedPhases", List.copyOf(requestedPhases));
            if (stage != null) m.put("stage", stage);
            if (pausedUntil != null) m.put("pausedUntil", pausedUntil);
            if (probesTotal > 0) {
                m.put("probesDone", probesDone);
                m.put("probesTotal", probesTotal);
            }
            if (windowTotal > 0) {
                m.put("windowIndex", windowIndex);
                m.put("windowTotal", windowTotal);
            }
            var pm = new LinkedHashMap<String, Object>();
            for (var e : phases.entrySet()) pm.put(e.getKey(), e.getValue().toJson());
            m.put("phases", pm);
            return m;
        }

        /** 对外展示的阶段状态：已完成任务里未请求的 pending 阶段不应再显示 pending。 */
        public String phaseStatus(String name) {
            var ph = phases.get(name);
            if (ph == null) return "pending";
            if (!requestedPhases.isEmpty() && !requestedPhases.contains(name)) {
                return "not_requested";
            }
            String s = ph.status;
            boolean finished = "completed".equals(status) || "cancelled".equals(status);
            if ("pending".equals(s) && requestedPhases.isEmpty() && finished) {
                return "not_requested";
            }
            return s;
        }

        static BackfillProgress fromJson(JsonObject obj) {
            var p = new BackfillProgress();
            var s = obj.getString("status");
            p.status = s != null ? s : "idle";
            p.startedAt = obj.getString("startedAt");
            p.completedAt = obj.getString("completedAt");
            p.sinceDate = obj.getString("sinceDate");
            var rp = obj.getArray("requestedPhases");
            if (rp != null) {
                for (int i = 0; i < rp.size(); i++) {
                    String name = rp.getString(i);
                    if (name != null && !name.isBlank()) p.requestedPhases.add(name);
                }
            }
            p.stage = obj.getString("stage");
            p.pausedUntil = obj.getString("pausedUntil");
            Integer pd = obj.getInt("probesDone");
            p.probesDone = pd != null ? pd : 0;
            Integer pt = obj.getInt("probesTotal");
            p.probesTotal = pt != null ? pt : 0;
            Integer wi = obj.getInt("windowIndex");
            p.windowIndex = wi != null ? wi : 0;
            Integer wt = obj.getInt("windowTotal");
            p.windowTotal = wt != null ? wt : 0;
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
        /** 备源拒绝数（锚点不一致/市场不支持）——不算失败，等主源恢复再补。 */
        public int sourceRejected;

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("status", status);
            m.put("completed", completed);
            m.put("total", total);
            m.put("errors", List.copyOf(errors));
            m.put("doneCodes", List.copyOf(doneCodes));
            m.put("sourceRejected", sourceRejected);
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
            var sr = obj.getInt("sourceRejected");
            p.sourceRejected = sr != null ? sr : 0;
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
