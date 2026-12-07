package com.jujin.harness.app.boot;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.kernel.CollectSettings;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.IndexCode;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.client.TencentRateLimiter;
import com.jujin.harness.market.collector.DataBackfillService;
import com.jujin.harness.market.collector.IndexKLineCollector;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.market.store.KLineStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 首启引导（docs/first-run.md §3–§9）。
 *
 * <p>状态机：pending → collecting → ready / failed。快速模式只采自选股 × 近 1 年，
 * 复用 {@link DataBackfillService#backfill(Set, List, LocalDate)}（它自带按股票列表、
 * 起始深度、断点续跑）。就绪判定是纯读操作，任何一方缺数据都会如实返回 false。
 *
 * <p>本类不做后台全量补数（那是下一步）；状态文件 {@code runtime/boot.json} 是
 * 首启流程的单一真源——存在即代表用户已经进过一次首启流程。
 */
public final class BootstrapService {

    private static final Logger LOG = LoggerFactory.getLogger(BootstrapService.class);

    /** 快速模式阶段：自选股 × 1 年的最小可诊断集。 */
    public static final Set<String> FAST_PHASES = Set.of(
        "stock_info", "kline_daily", "kline_weekly", "kline_monthly",
        "fundamentals", "news", "fundflow", "announcements");

    /** 老股票启动就绪至少 1 年日线（A 股约 250 个交易日）。 */
    static final int MIN_KLINE_BARS = 250;
    /** 上市不足 1 年的次新股：至少半年日线即可进入诊断（因子引擎下限 120）。 */
    static final int MIN_KLINE_BARS_RECENT = 120;
    static final int FUNDAMENTALS_QUARTERS = 16;

    private final AccountStore accounts;
    private final StockInfoIndex index;
    private final KLineStore klineStore;
    private final FundamentalsStore fundamentalsStore;
    private final IndexKLineStore indexKlineStore;
    private final LlmReadiness llm;
    private final DataBackfillService backfill;
    private final IndexKLineCollector indexCollector;
    private final BackgroundBackfillService background;
    private final SymbolSource symbols;
    private final Path stateFile;
    /** defer 令牌：手动开始 / 新一次 defer 都会自增，旧的在途任务据此作废。 */
    private final java.util.concurrent.atomic.AtomicLong deferToken =
        new java.util.concurrent.atomic.AtomicLong();

    @Inject
    public BootstrapService(AccountStore accounts, StockInfoIndex index, KLineStore klineStore,
                            FundamentalsStore fundamentalsStore, IndexKLineStore indexKlineStore,
                            LlmReadiness llm, DataBackfillService backfill,
                            IndexKLineCollector indexCollector,
                            BackgroundBackfillService background, SymbolSource symbols) {
        this(accounts, index, klineStore, fundamentalsStore, indexKlineStore, llm, backfill,
            indexCollector, background, symbols, defaultStateFile());
    }

    BootstrapService(AccountStore accounts, StockInfoIndex index, KLineStore klineStore,
                     FundamentalsStore fundamentalsStore, IndexKLineStore indexKlineStore,
                     LlmReadiness llm, DataBackfillService backfill,
                     IndexKLineCollector indexCollector,
                     BackgroundBackfillService background, SymbolSource symbols,
                     Path stateFile) {
        this.accounts = accounts;
        this.index = index;
        this.klineStore = klineStore;
        this.fundamentalsStore = fundamentalsStore;
        this.indexKlineStore = indexKlineStore;
        this.llm = llm;
        this.backfill = backfill;
        this.indexCollector = indexCollector;
        this.background = background;
        this.symbols = symbols;
        this.stateFile = stateFile;
    }

    public static Path defaultStateFile() {
        return DataLayout.runtimeDir().resolve("boot.json");
    }

    // ── 查询 ────────────────────────────────────────────────

    /**
     * 聚合状态：阶段、逐股就绪、门禁、回填进度。前端只靠这一个接口渲染准备页。
     *
     * <p>synchronized：观察即落盘（ready 持久化）与 background 调度必须与
     * {@link #start} 的状态迁移串行，否则并发 save 会丢 backgroundStage。
     */
    public synchronized Map<String, Object> status() {
        BootState state = BootState.load(stateFile);
        resetIfDataDirMoved(state);
        LocalDate since = state.sinceDate != null
            ? LocalDate.parse(state.sinceDate) : defaultSince();
        List<String> codes = state.watchlist.isEmpty() ? effectiveWatchlist() : state.watchlist;
        Set<String> skipped = new HashSet<>(state.skipped);

        var codesJson = new ArrayList<Map<String, Object>>();
        boolean allKline = true;
        boolean allFundamentals = true;
        boolean hasActive = false;
        for (String code : codes) {
            boolean isSkipped = skipped.contains(code);
            var kline = klineReadiness(code);
            int fundYears = fundamentalYears(code);
            boolean klineOk = kline.ready();
            boolean fundOk = fundYears >= FUNDAMENTALS_MIN_YEARS;
            if (!isSkipped) {
                hasActive = true;
                if (!klineOk) allKline = false;
                if (!fundOk) allFundamentals = false;
            }
            var row = new LinkedHashMap<String, Object>();
            row.put("code", code);
            row.put("name", name(code));
            row.put("klineReady", klineOk);
            row.put("klineBars", kline.bars());
            row.put("klineRequired", kline.required());
            if (kline.earliest() != null) row.put("klineEarliest", kline.earliest().toString());
            row.put("fundamentalsReady", fundOk);
            row.put("fundamentalsYears", fundYears);
            row.put("fundamentalsRequired", FUNDAMENTALS_MIN_YEARS);
            row.put("skipped", isSkipped);
            String reason = notReadyReason(kline, fundYears);
            if (!reason.isEmpty()) row.put("notReadyReason", reason);
            codesJson.add(row);
        }

        boolean llmReady = llm != null && llm.ready();
        boolean benchmarkReady = benchmarkReady();
        int indexCount = index != null ? index.size() : 0;
        boolean ready = llmReady && indexCount > 0 && hasActive
            && allKline && allFundamentals && benchmarkReady;

        String stage = settleReady(state, ready);

        var json = new LinkedHashMap<String, Object>();
        json.put("stage", stage);
        var layout = new LinkedHashMap<String, Object>();
        layout.put("appDataDir", DataLayout.appDataDir().toString());
        layout.put("source", DataLayout.appDataDirSource());
        // 易失目录（http.port/app.pid）：XDG_RUNTIME_DIR 存在时落 tmpfs，运维据此确认落点
        layout.put("ephemeralDir", DataLayout.ephemeralDir().toString());
        layout.put("ephemeralSource", DataLayout.ephemeralDirSource());
        // 布局模式：legacy（老用户沿用 ~/.free-harness）/ xdg（新装）。与 source（app 级落点来源）并列。
        layout.put("mode", DataLayout.layoutModeName());
        layout.put("configDir", DataLayout.configDir().toString());
        layout.put("logsDir", DataLayout.logsDir().toString());
        json.put("layout", layout);
        json.put("ready", ready);
        json.put("mode", state.mode);
        json.put("sinceDate", since.toString());
        json.put("startedAt", state.startedAt);
        json.put("completedAt", state.completedAt);
        if (state.error != null) json.put("error", state.error);
        json.put("llm", Map.of("configured", llmReady));
        json.put("indexCount", indexCount);
        json.put("benchmarkReady", benchmarkReady);
        json.put("watchlist", codesJson);
        json.put("skipped", List.copyOf(state.skipped));
        if (backfill != null) {
            json.put("running", backfill.isRunning());
            // 精简进度：去掉 doneCodes / errors 明细（5000+ 码 ≈ 200KB，前端 2.5s 轮询一次）
            json.put("phases", compactPhases(backfill.loadProgress().toJson()));
        }
        var bg = new LinkedHashMap<String, Object>();
        bg.put("stage", state.backgroundStage);
        if (state.backgroundSinceDate != null) bg.put("sinceDate", state.backgroundSinceDate);
        if (state.backgroundCompletedAt != null) bg.put("completedAt", state.backgroundCompletedAt);
        if (state.backgroundError != null) bg.put("error", state.backgroundError);
        json.put("background", bg);
        return json;
    }

    // ── 动作 ────────────────────────────────────────────────

    /**
     * 启动快速初始化：自选股 × sinceYears（默认 {@code collect.historyYears} = 3 年，年初对齐）。
     *
     * @param requestedCodes 显式传入则同时写入 default 账户自选；null/空 = 用现有自选或预置 10 只
     */
    public synchronized Map<String, Object> start(List<String> requestedCodes, Integer sinceYears) {
        // 手动开始 → 作废任何在途的 defer 自动准备（P2-A）
        deferToken.incrementAndGet();
        // 窗口/地板是参数校验：非法请求在任何服务状态下都该是 400，先在触碰回填服务之前拦下
        int years = sinceYears == null ? historyYears() : CollectSettings.clampYears(sinceYears);
        LocalDate since = CollectSettings.yearAlignedSince(TimeUtils.nowCn(), years);
        if (CollectSettings.beforeFloor(since)) {
            // 地板之上才是可信区间（前复权历史在地板以下会被摊薄失真）——明确拒绝，不静默钳制
            throw new IllegalArgumentException(CollectSettings.floorMessage(since));
        }
        if (backfill == null) throw new IllegalStateException("回填服务不可用");
        if (backfill.isRunning()) {
            // 首启优先：全新库启动时首次自举 / 启动自愈会占住单飞回填数小时，
            // 用户点「开始准备」必须能抢占（取消自动任务 → 等 idle → 跑 10 只快速模式）。
            // 已就绪之后的回填（手动全量）仍按原语义 409，不打断用户自己的任务。
            if ("ready".equals(BootState.load(stateFile).stage)) {
                throw new BusyException("回填已在运行中，请等待完成");
            }
            LOG.info("[boot] first-run preempts running backfill (cancel + wait idle)");
            backfill.cancel();
            if (!waitBackfillIdle(60_000L)) {
                throw new BusyException("回填已在运行中，请等待完成");
            }
        }

        List<String> codes = requestedCodes != null && !requestedCodes.isEmpty()
            ? validate(requestedCodes) : effectiveWatchlist();
        if (codes.isEmpty()) throw new IllegalArgumentException("自选股为空：请先添加至少 1 只股票");

        if (requestedCodes != null && !requestedCodes.isEmpty() && accounts != null) {
            accounts.watchlistReplace(AccountStore.DEFAULT_ID, codes);
        }

        BootState state = new BootState();
        state.stage = "collecting";
        state.mode = "fast";
        state.sinceDate = since.toString();
        state.startedAt = Instant.now().toString();
        state.watchlist = new ArrayList<>(codes);
        save(state);

        final List<String> runCodes = List.copyOf(codes);
        Thread.ofVirtual().name("boot-fast").start(() -> {
            try {
                // 基准指数（5 只）不依赖个股回填，先采：就绪判定含 benchmarkReady，
                // 而 warmup 的那次采集是 best-effort，限流时会是 0 根（2026-11-19 实测）。
                BenchResult bench = collectBenchmarkIndices();
                backfill.backfill(FAST_PHASES, runCodes, since);
                BootState done = BootState.load(stateFile);
                boolean ok = Boolean.TRUE.equals(status().get("ready"));
                done.stage = ok ? "ready" : "failed";
                if (!ok) {
                    // 失败原因按「下一步能做什么」排序：缺 Key 最可操作，其次数据源
                    if (llm != null && !llm.ready()) {
                        done.error = "LLM 未配置：请先在准备页填入 API Key";
                    } else if (!bench.ok() || !benchmarkReady()) {
                        done.error = bench.cooldownRemainingMs() > 0
                            ? "基准指数采集失败（数据源限流，剩余冷却 "
                                + (bench.cooldownRemainingMs() / 1000) + "s），请稍后重试"
                            : "基准指数未采到数据（源端返回空），请稍后重试";
                    } else {
                        done.error = "快速采集完成但未达就绪条件（可重试或检查数据源）";
                    }
                }
                done.completedAt = Instant.now().toString();
                save(done);
                LOG.info("[boot] fast bootstrap finished: {} ({} codes)", done.stage, runCodes.size());
                if (ok && background != null) background.schedule();
            } catch (Exception e) {
                LOG.warn("[boot] fast bootstrap failed: {}", e.getMessage());
                BootState failed = BootState.load(stateFile);
                failed.stage = "failed";
                failed.error = e.getMessage();
                failed.completedAt = Instant.now().toString();
                save(failed);
            }
        });
        return status();
    }

    /**
     * 跳过准备页（P2-A）：用户直接进主界面，但数据准备不能就这么没了。
     *
     * <p>{@code bootstrap.background.delaySeconds}（默认 90s）后仍未就绪 → 自动执行快速采集
     * （自选为空则用预置 10 只），完成后由现有链路接力后台全量。延迟内用户手动点
     * 「开始准备」→ {@link #start} 自增 token，本次 defer 作废。
     */
    public synchronized Map<String, Object> defer() {
        long token = deferToken.incrementAndGet();
        int delay = background != null ? background.delaySeconds() : 90;
        LOG.info("[boot] defer accepted — auto-prepare in {}s if still not ready", delay);
        Thread.ofVirtual().name("boot-defer").start(() -> runDeferred(token, delay));
        return status();
    }

    private void runDeferred(long token, int delaySeconds) {
        try {
            Thread.sleep(delaySeconds * 1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        // 虚拟线程里抛出的异常没人接，会静默结束——自动准备就悄悄没了。
        // 复核/启动的任何失败都必须留痕（数据没准备好是用户能感知的事）。
        try {
            deferredStart(token);
        } catch (Exception e) {
            LOG.warn("[boot] defer auto-start skipped: {}", e.getMessage());
        }
    }

    /**
     * 到点复核（与 {@link #start} 同锁，互斥）：token 未变且仍未就绪才自动准备。
     * 用户在延迟内手动开始会自增 token → 这里为 false，defer 作废。
     */
    synchronized boolean shouldAutoStart(long token) {
        return deferToken.get() == token && !Boolean.TRUE.equals(status().get("ready"));
    }

    /** 当前 defer 令牌（测试用：核对手动开始是否已作废在途 defer）。 */
    long deferTokenValue() {
        return deferToken.get();
    }

    /** 到点后在同一把锁里复核 token 与就绪态——避免与用户手动开始抢跑。 */
    /** 包可见：测试直接驱动到点动作，不依赖虚拟线程调度（CI 负载下 2s 等待会 flake）。 */
    synchronized void deferredStart(long token) {
        if (!shouldAutoStart(token)) {
            LOG.info("[boot] defer cancelled — already ready or user started preparation manually");
            return;
        }
        LOG.info("[boot] defer: preparing data automatically now");
        try {
            start(null, null);
        } catch (Exception e) {
            LOG.warn("[boot] defer auto-start failed: {}", e.getMessage());
        }
    }

    /** 默认采集窗口起点：{@code collect.historyYears}（默认 3 年，年初对齐）。 */
    LocalDate defaultSince() {
        return CollectSettings.yearAlignedSince(TimeUtils.nowCn(), historyYears());
    }

    /** 配置的采集年数（{@code collect.historyYears}，钳 1–10）。 */
    int historyYears() {
        String raw = symbols != null ? symbols.resolve(CollectSettings.HISTORY_YEARS_KEY, null) : null;
        return CollectSettings.parseYears(raw);
    }

    /** 跳过一只采不到数据的自选：标记降级，不阻塞进入主界面。 */
    public synchronized Map<String, Object> skipStock(String code) {
        String c = code == null ? "" : code.trim();
        if (!c.matches("\\d{6}")) throw new IllegalArgumentException("非法代码: " + code);
        BootState state = BootState.load(stateFile);
        if (!state.skipped.contains(c)) {
            state.skipped.add(c);
            save(state);
            LOG.info("[boot] skipped stock {} (degraded)", c);
        }
        return status();
    }

    // ── 内部 ────────────────────────────────────────────────

    /**
     * 观察即落盘（P1-A）：数据已就绪时，无论原 stage 是 pending / collecting / failed，
     * 一律落盘 ready、清 error。返回对外 stage。
     *
     * <p>旧实现只认 pending——failed 之后再无恢复路径（用户重试成功也永远停在 failed），
     * collecting 中途崩溃留下的残档同理。就绪判定是纯读，数据真的齐了就该认。
     */
    String settleReady(BootState state, boolean ready) {
        if (!ready) return state.stage;
        if (!"ready".equals(state.stage) || state.error != null) {
            String was = state.stage + (state.error != null ? " / " + state.error : "");
            state.stage = "ready";
            state.completedAt = Instant.now().toString();
            state.error = null;
            save(state);
            LOG.info("[boot] readiness observed (was {}) — persisted stage=ready", was);
        }
        // 幂等调度：老库升级、失败重试成功都要能进后台全量补数
        if (background != null) background.schedule();
        return "ready";
    }

    /**
     * 数据落点变了 = 视为首启：换安装目录、改 {@code HARNESS_APP_DIR}、用户池新增/消失，
     * 都会让 boot.json 里的 ready 与新目录对不上。此时把 stage 打回 pending 重新自举
     * （就绪判定是纯读，数据真在的话本次 {@link #status()} 会立刻再落回 ready）。
     */
    private void resetIfDataDirMoved(BootState state) {
        String current = DataLayout.appDataDir().toString();
        if (current.equals(state.appDataDir)) return;
        LOG.info("[boot] app data dir differs from boot.json ({} → {}) — treating as first run "
            + "(stage=pending)", state.appDataDir, current);
        state.stage = "pending";
        state.startedAt = null;
        state.completedAt = null;
        state.error = null;
        save(state);   // save 会盖章新的 appDataDir
    }

    /** 等回填停下：cancel() 是逐码检查的，正常几秒内退出；超时返回 false。 */
    private boolean waitBackfillIdle(long maxWaitMs) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (backfill.isRunning()) {
            if (System.currentTimeMillis() >= deadline) return false;
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    /** 基准指数采集结果：是否拿到数据 + 失败时的腾讯剩余冷却（给用户看原因）。 */
    record BenchResult(boolean ok, long cooldownRemainingMs) {}

    /** 重试等待上限：冷却最长 600s，等满会拖死首启；封顶 150s 后交给用户重试。 */
    static final long BENCH_RETRY_CAP_MS = 150_000L;

    /**
     * 纯函数（可测）：限流中按真实剩余冷却等（封顶 {@value #BENCH_RETRY_CAP_MS}ms），
     * 否则用 2s 起步的短退避。
     */
    static long retryWaitMs(long cooldownRemainingMs, int attempt) {
        if (cooldownRemainingMs > 0) return Math.min(cooldownRemainingMs, BENCH_RETRY_CAP_MS);
        return Math.min(attempt * 2000L, BENCH_RETRY_CAP_MS);
    }

    /**
     * 采集基准指数（5 只），最多 3 次重试。
     *
     * <p>P2-B：退避不再拍脑袋 2s/4s——腾讯限流冷却有确切剩余时间
     * （{@link TencentRateLimiter#remainingCooldownMs()}），按它等（封顶
     * {@value #BENCH_RETRY_CAP_MS}ms），否则冷却期内重试必然空响。
     *
     * <p><b>0 根不算成功</b>：源端放行但返回空也是 0 根，旧实现把这种码记成 ok，
     * 日志里「5 ok」与「0 根」自相矛盾。
     */
    BenchResult collectBenchmarkIndices() {
        if (indexCollector == null) return new BenchResult(true, 0);
        for (int attempt = 1; attempt <= 3; attempt++) {
            IndexKLineCollector.CollectResult result = null;
            try {
                result = indexCollector.collectAllDetailed();
            } catch (Exception e) {
                LOG.warn("[boot] benchmark index collect failed (attempt {}): {}", attempt, e.getMessage());
            }
            boolean gotBars = result != null && !result.nothingCollected();
            if (gotBars && benchmarkReady()) return new BenchResult(true, 0);

            long cooldown = TencentRateLimiter.INSTANCE.remainingCooldownMs();
            if (attempt == 3) {
                LOG.warn("[boot] benchmark indexes still missing after 3 attempts "
                    + "(last bars={}, cooldown remaining {}s)",
                    result != null ? result.bars() : 0, cooldown / 1000);
                return new BenchResult(false, cooldown);
            }
            long waitMs = retryWaitMs(cooldown, attempt);
            LOG.info("[boot] benchmark indexes missing (attempt {}, bars={}, cooldown {}s) "
                + "— retry in {}ms", attempt, result != null ? result.bars() : 0,
                cooldown / 1000, waitMs);
            try {
                Thread.sleep(waitMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new BenchResult(false, TencentRateLimiter.INSTANCE.remainingCooldownMs());
            }
        }
        return new BenchResult(benchmarkReady(), TencentRateLimiter.INSTANCE.remainingCooldownMs());
    }

    /**
     * 精简回填进度（纯函数）：只留状态/计数，去掉 doneCodes 与 errors 明细。
     * total 归一到 ≥ completed，避免历史进度里 total=1 导致百分比失真。
     */
    static Map<String, Object> compactPhases(Map<String, Object> raw) {
        var out = new LinkedHashMap<String, Object>();
        if (raw == null) return out;
        out.put("status", raw.get("status"));
        out.put("startedAt", raw.get("startedAt"));
        out.put("completedAt", raw.get("completedAt"));
        if (raw.get("sinceDate") != null) out.put("sinceDate", raw.get("sinceDate"));
        var phases = new LinkedHashMap<String, Object>();
        if (raw.get("phases") instanceof Map<?, ?> nested) {
            for (var e : nested.entrySet()) {
                if (!(e.getValue() instanceof Map<?, ?> p)) continue;
                int completed = intOf(p.get("completed"));
                var one = new LinkedHashMap<String, Object>();
                one.put("status", p.get("status") != null ? String.valueOf(p.get("status")) : "pending");
                one.put("completed", completed);
                one.put("total", Math.max(intOf(p.get("total")), completed));
                one.put("errorCount", p.get("errors") instanceof List<?> list ? list.size() : 0);
                phases.put(String.valueOf(e.getKey()), one);
            }
        }
        out.put("phases", phases);
        return out;
    }

    private static int intOf(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    private void save(BootState state) {
        try {
            state.save(stateFile);
        } catch (Exception e) {
            LOG.warn("[boot] state save failed ({}): {}", stateFile, e.getMessage());
        }
    }

    private List<String> effectiveWatchlist() {
        if (accounts != null) {
            var current = new ArrayList<>(accounts.watchlist(AccountStore.DEFAULT_ID));
            if (!current.isEmpty()) return current;
        }
        var known = index != null ? new HashSet<>(index.allCnCodes()) : Set.<String>of();
        String override = symbols != null ? symbols.resolve(DefaultWatchlist.CONFIG_KEY, null) : null;
        return DefaultWatchlist.resolve(override, known);
    }

    private List<String> validate(List<String> requested) {
        var known = index != null ? new HashSet<>(index.allCnCodes()) : Set.<String>of();
        var out = new LinkedHashSet<String>();
        for (String raw : requested) {
            String c = raw == null ? "" : raw.trim();
            if (!c.matches("\\d{6}")) continue;
            if (!known.isEmpty() && !known.contains(c)) continue;
            out.add(c);
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("自选股全部无效（需 6 位 A 股代码且在股票索引内）");
        }
        return new ArrayList<>(out);
    }

    private static final int FUNDAMENTALS_MIN_YEARS = 2;

    /** K 线就绪明细：既给 boolean，也给 TUI 展示“差多少”的数字。 */
    record KlineReadiness(LocalDate earliest, long bars, int required, boolean ready) {}

    private KlineReadiness klineReadiness(String code) {
        if (klineStore == null) return new KlineReadiness(null, 0, MIN_KLINE_BARS, false);
        var earliest = klineStore.earliestDate(code, Market.CN, KLineStore.Period.DAILY);
        long bars = klineStore.count(code, Market.CN, KLineStore.Period.DAILY);
        LocalDate today = com.jujin.harness.market.TimeUtils.nowCn();
        int required = klineMinBars(earliest.orElse(null), today);
        return new KlineReadiness(earliest.orElse(null), bars, required, bars >= required);
    }

    /**
     * K 线就绪判定：
     * <ul>
     *   <li>老股票：至少 250 根（约 1 年）；</li>
     *   <li>上市不足 1 年：至少 120 根（半年，因子引擎下限），按自身上市后历史判断；</li>
     *   <li>不能用“最早一根必须早于 since”：次新股最早 K 线天然晚于 since，否则会永久卡住。</li>
     * </ul>
     */
    static int klineMinBars(LocalDate earliest, LocalDate today) {
        if (earliest == null || today == null) return MIN_KLINE_BARS;
        boolean listedWithinOneYear = earliest.isAfter(today.minusYears(1));
        return listedWithinOneYear ? MIN_KLINE_BARS_RECENT : MIN_KLINE_BARS;
    }

    static boolean klineReadyFor(LocalDate earliest, long bars, LocalDate today) {
        if (earliest == null || today == null) return false;
        return bars >= klineMinBars(earliest, today);
    }

    private int fundamentalYears(String code) {
        if (fundamentalsStore == null) return 0;
        var earliest = fundamentalsStore.earliestDate(code);
        if (earliest.isEmpty()) return 0;
        var years = new HashSet<String>();
        for (String line : fundamentalsStore.queryHistory(code, TimeUtils.nowCn(), 90, FUNDAMENTALS_QUARTERS)) {
            try {
                JsonObject obj = JsonUtils.parseObject(line);
                String reportDate = obj != null ? obj.getString("reportDate") : null;
                if (reportDate != null && reportDate.length() >= 4) {
                    years.add(reportDate.substring(0, 4));
                }
            } catch (Exception ignored) {
                // 单行损坏不影响整体判定
            }
        }
        return years.size();
    }

    /** 给 TUI/Web 的明确阻塞原因；就绪返回空串。 */
    static String notReadyReason(KlineReadiness kline, int fundYears) {
        var reasons = new ArrayList<String>();
        if (kline != null && !kline.ready()) {
            if (kline.bars() <= 0) {
                reasons.add("无日线（要求 ≥" + kline.required() + " 根）");
            } else {
                reasons.add("日线 " + kline.bars() + " 根 < " + kline.required());
            }
        }
        if (fundYears < FUNDAMENTALS_MIN_YEARS) {
            reasons.add("财报年度 " + fundYears + " < " + FUNDAMENTALS_MIN_YEARS);
        }
        return String.join("；", reasons);
    }

    private boolean benchmarkReady() {
        if (indexKlineStore == null) return false;
        for (String code : IndexCode.DEFAULT_SET) {
            if (indexKlineStore.latestDate(code).isPresent()) return true;
        }
        return false;
    }

    private String name(String code) {
        try {
            var identity = index != null ? index.getIdentity(code) : null;
            return identity != null && identity.name() != null ? identity.name() : "";
        } catch (Exception e) {
            return "";
        }
    }

    /** 回填已在运行 → 409。 */
    public static final class BusyException extends RuntimeException {
        public BusyException(String message) { super(message); }
    }
}
