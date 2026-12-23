package com.jujin.harness.app.boot;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.harness.market.collect.CollectSettings;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.collector.DataBackfillService;
import com.jujin.harness.market.collector.DataCollector;
import com.jujin.harness.market.collector.UserActivitySignal;
import com.jujin.harness.market.service.StockInfoIndex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 首启后台全量补数（docs/first-run.md §6）：进入主界面后延迟启动，用户请求让路。
 *
 * <ul>
 *   <li><b>延迟</b>：{@value #DELAY_KEY}（默认 90 秒）——先把首屏让给用户；</li>
 *   <li><b>范围</b>：全部 universe × 全阶段，深度 {@value #DEPTH_KEY}（默认 5 年）；</li>
 *   <li><b>让路</b>：{@link DataBackfillService.Gate} 在每个代码前检查用户活动信号与
 *       采集器状态，用户触发 ensure_data / request_collection 后暂停，
 *       静默 {@value #COOLDOWN_KEY}（默认 15 秒）后续跑；</li>
 *   <li><b>续跑</b>：sinceDate 持久化在 {@code boot.json}，重启后同口径继续
 *       （doneCodes 保留）；</li>
 *   <li><b>可关</b>：{@value #ENABLED_KEY}=false 完全关闭。</li>
 * </ul>
 */
public final class BackgroundBackfillService {

    private static final Logger LOG = LoggerFactory.getLogger(BackgroundBackfillService.class);

    public static final String ENABLED_KEY = "bootstrap.background.enabled";
    public static final String DELAY_KEY = "bootstrap.background.delaySeconds";
    public static final String DEPTH_KEY = "bootstrap.background.depthYears";
    public static final String COOLDOWN_KEY = "bootstrap.background.cooldownSeconds";

    static final int DEFAULT_DELAY_SECONDS = 90;
    static final int DEFAULT_DEPTH_YEARS = 5;
    static final int DEFAULT_COOLDOWN_SECONDS = 15;

    private final DataBackfillService backfill;
    private final StockInfoIndex index;
    private final DataCollector collector;
    private final UserActivitySignal activity;
    private final SymbolSource symbols;
    private final Path stateFile;
    private final AtomicBoolean scheduled = new AtomicBoolean(false);

    @Inject
    public BackgroundBackfillService(DataBackfillService backfill, StockInfoIndex index,
                                     DataCollector collector, UserActivitySignal activity,
                                     SymbolSource symbols) {
        this(backfill, index, collector, activity, symbols, BootstrapService.defaultStateFile());
    }

    BackgroundBackfillService(DataBackfillService backfill, StockInfoIndex index,
                              DataCollector collector, UserActivitySignal activity,
                              SymbolSource symbols, Path stateFile) {
        this.backfill = backfill;
        this.index = index;
        this.collector = collector;
        this.activity = activity;
        this.symbols = symbols;
        this.stateFile = stateFile;
    }

    /**
     * 后台全量补数默认<b>关闭</b>（2026-11-19）：只在用户显式要求时才跑
     * （agent 的 {@code backfill_data {all:true}} 或"把全市场补齐"）。
     * 默认开会在用户没要求时占满单飞回填服务与上游配额。
     */
    public boolean enabled() {
        String v = symbols != null ? symbols.resolve(ENABLED_KEY, "false") : "false";
        return "true".equalsIgnoreCase(v);
    }

    public int delaySeconds() {
        return setting(DELAY_KEY, DEFAULT_DELAY_SECONDS, 0, 3600);
    }

    /**
     * 后台全量补数深度：显式 {@code bootstrap.background.depthYears} 优先，
     * 否则跟随统一窗口 {@code collect.historyYears}（默认 3）。起点按年初对齐。
     */
    public int depthYears() {
        String raw = symbols != null ? symbols.resolve(DEPTH_KEY, null) : null;
        if (raw != null && !raw.isBlank()) return clampInt(raw, DEFAULT_DEPTH_YEARS, 1, 20);
        String years = symbols != null
            ? symbols.resolve(CollectSettings.HISTORY_YEARS_KEY, null) : null;
        return CollectSettings.parseYears(years);
    }

    public int cooldownSeconds() {
        return setting(COOLDOWN_KEY, DEFAULT_COOLDOWN_SECONDS, 1, 600);
    }

    /**
     * 幂等调度：done 或本进程已有线程时不重复启动。
     *
     * <p>P1-B：能走到 CAS 之后，就说明**本进程没有活线程**（{@code scheduled} 标志
     * 是进程内真源）。此时文件里若还写着 {@code running}/{@code scheduled}，只能是上个
     * 进程异常退出留下的残档——旧实现直接 return，于是后台全量补数永远不再启动。
     * 现在重置 pending 并在本次调用里重新调度（{@code backgroundSinceDate} 保留，
     * 断点续跑口径不变）。
     */
    public synchronized void schedule() {
        if (!enabled()) {
            // 默认关闭：只说一次，让用户知道"没在后台偷偷跑全市场"
            LOG.info("[boot-bg] 后台全量补数未启用（{} 默认为 false）——"
                + "需要时用 agent 的 backfill_data {all:true} 或设 {} =true",
                ENABLED_KEY, ENABLED_KEY);
            return;
        }
        if (!scheduled.compareAndSet(false, true)) return;
        BootState state = BootState.load(stateFile);
        if ("done".equals(state.backgroundStage)) {
            scheduled.set(false);
            return;
        }
        if ("running".equals(state.backgroundStage) || "scheduled".equals(state.backgroundStage)) {
            LOG.warn("[boot-bg] stale backgroundStage={} with no live thread (previous run exited "
                + "abnormally) — resetting to pending and rescheduling", state.backgroundStage);
            state.backgroundStage = "pending";
            state.backgroundError = null;
            save(state);   // backgroundSinceDate 保留 → 续跑同口径
        }
        state.backgroundStage = "scheduled";
        if (state.backgroundSinceDate == null) {
            // 年初对齐（同任务续跑不改口径：已有值原样保留）
            state.backgroundSinceDate =
                CollectSettings.yearAlignedSince(TimeUtils.nowCn(), depthYears()).toString();
        }
        save(state);
        LOG.info("[boot-bg] scheduled — delay {}s, depth {}y, since {}",
            delaySeconds(), depthYears(), state.backgroundSinceDate);
        Thread.ofVirtual().name("boot-background").start(this::run);
    }

    private void run() {
        try {
            sleepSeconds(delaySeconds());
            BootState state = BootState.load(stateFile);
            if (!"ready".equals(state.stage)) {
                LOG.info("[boot-bg] skipped — fast bootstrap not ready (stage={})", state.stage);
                state.backgroundStage = "pending";
                save(state);
                scheduled.set(false);
                return;
            }
            if (!waitBackfillIdle(5 * 60_000L)) {
                BootState busy = BootState.load(stateFile);
                busy.backgroundStage = "pending";
                busy.backgroundError = "回填服务忙，后台补数本次跳过";
                save(busy);
                scheduled.set(false);
                return;
            }
            state = BootState.load(stateFile);
            state.backgroundStage = "running";
            save(state);

            LocalDate since = LocalDate.parse(state.backgroundSinceDate);
            var codes = new ArrayList<>(index != null ? index.allCnCodes() : java.util.Set.<String>of());
            LOG.info("[boot-bg] running — {} codes since {}", codes.size(), since);
            backfill.setGate(this::awaitQuiet);
            try {
                backfill.backfill(BootstrapService.FAST_PHASES, codes, since);
            } finally {
                backfill.setGate(null);
            }
            BootState done = BootState.load(stateFile);
            done.backgroundStage = "done";
            done.backgroundCompletedAt = Instant.now().toString();
            save(done);
            LOG.info("[boot-bg] done");
        } catch (Exception e) {
            LOG.warn("[boot-bg] failed: {}", e.getMessage());
            BootState failed = BootState.load(stateFile);
            failed.backgroundStage = "failed";
            failed.backgroundError = e.getMessage();
            save(failed);
        }
    }

    /** 让路：用户活动窗口内、用户采集在跑、或回测在跑/等待时暂停（500ms 复查）。 */
    private void awaitQuiet() {
        while (true) {
            boolean userRecent = activity != null
                && activity.activeWithin(cooldownSeconds() * 1000L);
            boolean collecting = collector != null && collector.isCollecting();
            boolean backtest = com.jujin.harness.backtest.guard.BacktestGuard.isRunning()
                || com.jujin.harness.backtest.guard.BacktestGuard.isBacktestPending();
            if (!userRecent && !collecting && !backtest) return;
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private boolean waitBackfillIdle(long maxWaitMs) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (backfill.isRunning() && System.currentTimeMillis() < deadline) {
            sleepSeconds(2);
        }
        return !backfill.isRunning();
    }

    private int setting(String key, int def, int min, int max) {
        String raw = symbols != null ? symbols.resolve(key, null) : null;
        return clampInt(raw, def, min, max);
    }

    /** 纯函数（可测）：空/非法 → 默认；越界钳制。 */
    static int clampInt(String raw, int def, int min, int max) {
        if (raw == null || raw.isBlank()) return def;
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(raw.trim())));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private void save(BootState state) {
        try {
            state.save(stateFile);
        } catch (Exception e) {
            LOG.warn("[boot-bg] state save failed: {}", e.getMessage());
        }
    }

    private static void sleepSeconds(int seconds) {
        if (seconds <= 0) return;
        try {
            Thread.sleep(seconds * 1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
