package com.jujin.harness.app.boot;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.IndexCode;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.collector.DataBackfillService;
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

    static final int MIN_KLINE_BARS = 120;
    static final int FUNDAMENTALS_QUARTERS = 16;

    private final AccountStore accounts;
    private final StockInfoIndex index;
    private final KLineStore klineStore;
    private final FundamentalsStore fundamentalsStore;
    private final IndexKLineStore indexKlineStore;
    private final LlmReadiness llm;
    private final DataBackfillService backfill;
    private final BackgroundBackfillService background;
    private final SymbolSource symbols;
    private final Path stateFile;

    @Inject
    public BootstrapService(AccountStore accounts, StockInfoIndex index, KLineStore klineStore,
                            FundamentalsStore fundamentalsStore, IndexKLineStore indexKlineStore,
                            LlmReadiness llm, DataBackfillService backfill,
                            BackgroundBackfillService background, SymbolSource symbols) {
        this(accounts, index, klineStore, fundamentalsStore, indexKlineStore, llm, backfill,
            background, symbols, defaultStateFile());
    }

    BootstrapService(AccountStore accounts, StockInfoIndex index, KLineStore klineStore,
                     FundamentalsStore fundamentalsStore, IndexKLineStore indexKlineStore,
                     LlmReadiness llm, DataBackfillService backfill,
                     BackgroundBackfillService background, SymbolSource symbols,
                     Path stateFile) {
        this.accounts = accounts;
        this.index = index;
        this.klineStore = klineStore;
        this.fundamentalsStore = fundamentalsStore;
        this.indexKlineStore = indexKlineStore;
        this.llm = llm;
        this.backfill = backfill;
        this.background = background;
        this.symbols = symbols;
        this.stateFile = stateFile;
    }

    public static Path defaultStateFile() {
        return DataLayout.runtimeDir().resolve("boot.json");
    }

    // ── 查询 ────────────────────────────────────────────────

    /** 聚合状态：阶段、逐股就绪、门禁、回填进度。前端只靠这一个接口渲染准备页。 */
    public Map<String, Object> status() {
        BootState state = BootState.load(stateFile);
        LocalDate since = state.sinceDate != null
            ? LocalDate.parse(state.sinceDate) : TimeUtils.nowCn().minusYears(1);
        List<String> codes = state.watchlist.isEmpty() ? effectiveWatchlist() : state.watchlist;
        Set<String> skipped = new HashSet<>(state.skipped);

        var codesJson = new ArrayList<Map<String, Object>>();
        boolean allKline = true;
        boolean allFundamentals = true;
        boolean hasActive = false;
        for (String code : codes) {
            boolean isSkipped = skipped.contains(code);
            boolean kline = klineReady(code, since);
            boolean fund = fundamentalsReady(code, since);
            if (!isSkipped) {
                hasActive = true;
                if (!kline) allKline = false;
                if (!fund) allFundamentals = false;
            }
            var row = new LinkedHashMap<String, Object>();
            row.put("code", code);
            row.put("name", name(code));
            row.put("klineReady", kline);
            row.put("fundamentalsReady", fund);
            row.put("skipped", isSkipped);
            codesJson.add(row);
        }

        boolean llmReady = llm != null && llm.ready();
        boolean benchmarkReady = benchmarkReady();
        int indexCount = index != null ? index.size() : 0;
        boolean ready = llmReady && indexCount > 0 && hasActive
            && allKline && allFundamentals && benchmarkReady;

        String stage = state.stage;
        if (ready && !"collecting".equals(stage) && !"failed".equals(stage)) stage = "ready";

        var json = new LinkedHashMap<String, Object>();
        json.put("stage", stage);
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
            json.put("phases", backfill.loadProgress().toJson());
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
     * 启动快速初始化：自选股 × sinceYears（默认 1 年）。
     *
     * @param requestedCodes 显式传入则同时写入 default 账户自选；null/空 = 用现有自选或预置 10 只
     */
    public synchronized Map<String, Object> start(List<String> requestedCodes, Integer sinceYears) {
        if (backfill == null) throw new IllegalStateException("回填服务不可用");
        if (backfill.isRunning()) throw new BusyException("回填已在运行中，请等待完成");

        List<String> codes = requestedCodes != null && !requestedCodes.isEmpty()
            ? validate(requestedCodes) : effectiveWatchlist();
        if (codes.isEmpty()) throw new IllegalArgumentException("自选股为空：请先添加至少 1 只股票");

        int years = sinceYears == null ? 1 : Math.max(1, Math.min(10, sinceYears));
        LocalDate since = TimeUtils.nowCn().minusYears(years);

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
                backfill.backfill(FAST_PHASES, runCodes, since);
                BootState done = BootState.load(stateFile);
                boolean ok = Boolean.TRUE.equals(status().get("ready"));
                done.stage = ok ? "ready" : "failed";
                if (!ok) done.error = "快速采集完成但未达就绪条件（可重试或检查数据源）";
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

    private boolean klineReady(String code, LocalDate since) {
        if (klineStore == null) return false;
        var earliest = klineStore.earliestDate(code, Market.CN, KLineStore.Period.DAILY);
        if (earliest.isEmpty() || earliest.get().isAfter(since)) return false;
        return klineStore.count(code, Market.CN, KLineStore.Period.DAILY) >= MIN_KLINE_BARS;
    }

    private boolean fundamentalsReady(String code, LocalDate since) {
        if (fundamentalsStore == null) return false;
        var earliest = fundamentalsStore.earliestDate(code);
        if (earliest.isEmpty() || earliest.get().isAfter(since)) return false;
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
        return years.size() >= 2;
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
