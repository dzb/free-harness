package com.jujin.harness.strategy.adapter;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.harness.strategy.policy.TradingStrategy;

import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.engine.SignalProvider;
import com.jujin.harness.backtest.execution.AdjustType;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.indicator.CounterStrikeDetector;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.service.UniverseFilter;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.strategy.BatchFactorPipeline;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.Factor;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.harness.strategy.StockFactors;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.ScoringProfile;
import com.jujin.harness.factor.score.CustomBacktestScoreService;
import com.jujin.harness.factor.score.CustomFactorScorer;
import com.jujin.harness.factor.score.CustomScoringProfile;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import com.jujin.freeway.commons.json.JsonUtils;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 评分驱动信号源 — 基于 {@link FactorEngine} 多因子模型生成选股信号。
 *
 * <p>内在组合一个 TradingStrategy 和全量多因子评分能力，
 * 在每个交易日：全量评分 → 策略评估 → 输出操作指令。
 *
 * <p>FillModel（次日开盘成交）由 {@link BacktestEngine} 管理，
 * 与本类无关。
 */
public final class ScoringSignalProvider implements SignalProvider {

    private static final Logger LOG = LoggerFactory.getLogger(ScoringSignalProvider.class);

    private final TradingStrategy strategy;
    private final StockInfoIndex stockInfoIndex;
    private final FactorEngine factorEngine;
    private final KLineStore klineStore;
    private final FundamentalsStore finDataStore;
    private final SectorHeatService sectorHeatService;
    /** 行业分类历史（P1-4；可空，无则历史 industry 为空，不回退当前索引）。 */
    private final com.jujin.harness.market.store.IndustryHistoryStore industryHistory;

    /** 批量因子管道 — 非空时启用批量 I/O 模式替代逐股票循环。 */
    private final BatchFactorPipeline batchPipeline;

    /** 自定义画像模式（E5b）— 非空时评分走 CustomBacktestScoreService/PIT 面板。 */
    private final CustomScoringProfile customProfile;
    private final CustomFactorScorer customScorer;
    private final CustomFactorPanelStore customPanels;
    /** 规范化 per-ref 参数（profile 全部 custom refs；扁平/ per-ref 输入统一后的快照）。 */
    private final Map<String, Map<String, Object>> customRefParams;

    /** 评分刷新间隔（交易日），由策略能力 TradingStrategy.scoreRefreshInterval 提供
     *  (动量5 / 价值20 / GARP5)。 */
    private final int scoreRefreshInterval;

    /** 基本面出版延迟（天），取自策略能力 TradingStrategy.publishLagDays。 */
    private final int publishLagDays;

    /** 逆击回补开关 — 减半观察仓出现多头逆击信号时买回减掉仓位。 */
    private boolean counterStrikeBuyBack = true;

    /** 周K趋势确认开关 — 减半观察仓周K跌破5周均线时清剩余, 逆击回补需周K收复。 */
    private boolean weeklyTrendConfirm = true;

    private static final CounterStrikeDetector COUNTER_STRIKE = new CounterStrikeDetector();
    /** 持仓股每日实时评分开关 — 关闭后双确认使用每周全市场缓存分。 */
    private boolean heldDailyScoring = true;

    /** 评分缓存 — 避免每个交易日都重新评分全量 5000+ 股票 */
    private LocalDate scoreCacheDate;
    private List<StockScore> scoreCache;

    /** 持久化分数缓存目录 — 按(策略,日期)分片, JSONL格式 */
    /** 批量管道最低可信覆盖数 — 低于此值视为基本面数据退化, 回退全市场序列评分。 */
    private static final int MIN_BATCH_COVERAGE = 400;

    /** 评分缓存根目录 — 每次使用按当前 DataLayout 动态解析（避免类先加载后模块级沙箱切换冲突）。 */
    private static Path scoreCacheDir() {
        return com.jujin.harness.kernel.DataLayout.outputsDir().resolve("score-cache");
    }
    /** 因子/排序逻辑变更时隔离旧缓存，避免回测悄悄继续使用旧权重。 */
    // v19：QFQ 改 asOf 锚定 + 评分缓存键纳入标定/宇宙/分类与瞬时数据指纹。
    private static final String SCORE_CACHE_VERSION = "v19";

    /**
     * 清理已被当前版本淘汰的缓存文件（版本 < SCORE_CACHE_VERSION 且不在 legacy 迁移白名单）。
     * 旧版本文件永不再被读取 — 版本号内嵌文件名，读取侧只认当前版本；
     * legacy 前缀是仅有的合法降级读取路径（见 {@link #computeScoresAsOf}）。
     *
     * <p>由调度器每日 cleanup 调用；幂等，可安全重复执行。
     *
     * @return 删除的文件数
     */
    public static int cleanupStaleScoreCaches() {
        int deleted = 0;
        try {
            Path cacheRoot = scoreCacheDir();
            if (!Files.exists(cacheRoot)) return 0;
            try (var files = Files.list(cacheRoot)) {
                for (var f : (Iterable<Path>) files::iterator) {
                    String name = f.getFileName().toString();
                    if (!name.endsWith(".jsonl")) continue;
                    int us = name.indexOf('_');
                    if (us <= 0) continue;
                    String sid = name.substring(0, us);
                    String version = name.substring(us + 1);
                    int us2 = version.indexOf('_');
                    if (us2 > 0) version = version.substring(0, us2);
                    if (version.startsWith("v")) {
                        // 当前版本保留；旧版本仅在 legacy 迁移白名单内保留（v6 缺失时经迁移路径复用）
                        if (version.equals(SCORE_CACHE_VERSION)) continue;
                        if (version.compareTo(SCORE_CACHE_VERSION) < 0 && isLegacyPrefix(sid)) continue;
                    } else {
                        // 无版本号旧命名（{sid}_{date}.jsonl）— 读取侧只认 legacy 白名单前缀
                        if (isLegacyPrefix(sid)) continue;
                    }
                    try {
                        Files.deleteIfExists(f);
                        deleted++;
                    } catch (IOException ignored) {}
                }
            }
            // 自定义画像缓存：文件名必须为 {SCORE_CACHE_VERSION}_{sha256}.jsonl；
            // 版本前缀不匹配或缺失的旧文件一律清理。
            Path customDir = cacheRoot.resolve("custom");
            if (Files.isDirectory(customDir)) {
                try (var files = Files.list(customDir)) {
                    for (var f : (Iterable<Path>) files::iterator) {
                        String name = f.getFileName().toString();
                        if (!name.endsWith(".jsonl")) continue;
                        int us = name.indexOf('_');
                        String version = us > 0 ? name.substring(0, us) : "";
                        if (version.equals(SCORE_CACHE_VERSION)) continue;
                        try {
                            Files.deleteIfExists(f);
                            deleted++;
                        } catch (IOException ignored) {}
                    }
                }
            }
        } catch (IOException e) {
            LOG.warn("Score-cache cleanup failed: {}", e.getMessage());
        }
        return deleted;
    }

    /** legacy 迁移白名单 — 命中前缀的旧版本文件保留（v6 缺失时迁移复用）。 */
    private static boolean isLegacyPrefix(String sid) {
        return switch (sid) {
            case "value" -> true;
            default -> false;
        };
    }

    public ScoringSignalProvider(TradingStrategy strategy, StockInfoIndex stockInfoIndex,
                                  FactorEngine factorEngine,
                                  KLineStore klineStore,
                                  FundamentalsStore finDataStore,
                                  SectorHeatService sectorHeatService) {
        this(strategy, stockInfoIndex, factorEngine, klineStore, finDataStore, sectorHeatService, null);
    }

    /** 全参构造，含批量管道。 */
    public ScoringSignalProvider(TradingStrategy strategy, StockInfoIndex stockInfoIndex,
                                  FactorEngine factorEngine,
                                  KLineStore klineStore,
                                  FundamentalsStore finDataStore,
                                  SectorHeatService sectorHeatService,
                                  BatchFactorPipeline batchPipeline) {
        this(strategy, stockInfoIndex, factorEngine, klineStore, finDataStore,
            sectorHeatService, batchPipeline, null, null, null, Map.of());
    }

    /** 自定义画像回测信号源（E5b）：评分改读 asOf 当日 custom 面板 + profile 权重。 */
    public ScoringSignalProvider(TradingStrategy strategy, StockInfoIndex stockInfoIndex,
                                  FactorEngine factorEngine,
                                  KLineStore klineStore,
                                  FundamentalsStore finDataStore,
                                  SectorHeatService sectorHeatService,
                                  BatchFactorPipeline batchPipeline,
                                  CustomScoringProfile customProfile,
                                  CustomFactorScorer customScorer,
                                  CustomFactorPanelStore customPanels) {
        this(strategy, stockInfoIndex, factorEngine, klineStore, finDataStore,
            sectorHeatService, batchPipeline, customProfile, customScorer, customPanels, Map.of());
    }

    public ScoringSignalProvider(TradingStrategy strategy, StockInfoIndex stockInfoIndex,
                                  FactorEngine factorEngine,
                                  KLineStore klineStore,
                                  FundamentalsStore finDataStore,
                                  SectorHeatService sectorHeatService,
                                  BatchFactorPipeline batchPipeline,
                                  CustomScoringProfile customProfile,
                                  CustomFactorScorer customScorer,
                                  CustomFactorPanelStore customPanels,
                                  Map<String, ?> customParams) {
        this(strategy, stockInfoIndex, factorEngine, klineStore, finDataStore, sectorHeatService,
            batchPipeline, customProfile, customScorer, customPanels, customParams, null);
    }

    public ScoringSignalProvider(TradingStrategy strategy, StockInfoIndex stockInfoIndex,
                                  FactorEngine factorEngine,
                                  KLineStore klineStore,
                                  FundamentalsStore finDataStore,
                                  SectorHeatService sectorHeatService,
                                  BatchFactorPipeline batchPipeline,
                                  CustomScoringProfile customProfile,
                                  CustomFactorScorer customScorer,
                                  CustomFactorPanelStore customPanels,
                                  Map<String, ?> customParams,
                                  com.jujin.harness.market.store.IndustryHistoryStore industryHistory) {
        this.strategy = strategy;
        this.stockInfoIndex = stockInfoIndex;
        this.factorEngine = factorEngine;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.sectorHeatService = sectorHeatService;
        this.industryHistory = industryHistory;
        this.batchPipeline = batchPipeline;
        this.customProfile = customProfile;
        this.customScorer = customScorer;
        this.customPanels = customPanels;
        if (customProfile != null && customPanels == null) {
            throw new IllegalArgumentException("自定义画像缺少面板存储");
        }
        this.customRefParams = customProfile == null ? Map.of()
            : CustomBacktestScoreService.paramsByRef(customProfile, customPanels.registry(),
                customParams);
        // 逆击回补/评分刷新/出版延迟均从策略能力读取 (价值=关闭回补, 其余=开启; handler 可覆盖)
        this.counterStrikeBuyBack = strategy.counterStrikeBuyBack();
        this.scoreRefreshInterval = strategy.scoreRefreshInterval();
        this.publishLagDays = strategy.publishLagDays();
    }

    public ScoringSignalProvider withCounterStrikeBuyBack(boolean enabled) {
        this.counterStrikeBuyBack = enabled;
        return this;
    }

    /** 开关周K趋势确认(默认开启)。 */
    public ScoringSignalProvider withWeeklyTrendConfirm(boolean enabled) {
        this.weeklyTrendConfirm = enabled;
        return this;
    }

    /** 开关持仓股每日实时评分(默认开启)。 */
    public ScoringSignalProvider withHeldDailyScoring(boolean enabled) {
        this.heldDailyScoring = enabled;
        return this;
    }

    /** 返回自定义画像评分 provider 副本（保留当前逆击回补/周K确认/持仓每日评分开关）。 */
    public ScoringSignalProvider withCustomScoring(CustomScoringProfile profile,
                                                   CustomFactorScorer scorer,
                                                   CustomFactorPanelStore panels,
                                                   Map<String, ?> params) {
        if (profile == null) throw new IllegalArgumentException("custom profile 不能为空");
        var copy = new ScoringSignalProvider(strategy, stockInfoIndex, factorEngine, klineStore,
            finDataStore, sectorHeatService, batchPipeline, profile, scorer, panels, params,
            industryHistory);
        copy.counterStrikeBuyBack = this.counterStrikeBuyBack;
        copy.weeklyTrendConfirm = this.weeklyTrendConfirm;
        copy.heldDailyScoring = this.heldDailyScoring;
        return copy;
    }

    public ScoringSignalProvider withCustomScoring(CustomScoringProfile profile,
                                                   CustomFactorScorer scorer,
                                                   CustomFactorPanelStore panels) {
        return withCustomScoring(profile, scorer, panels, Map.of());
    }

    @Override
    public void resetRunCaches() {
        scoreCacheDate = null;
        scoreCache = null;
        com.jujin.harness.strategy.FactorCache.GLOBAL.clear();
        if (factorEngine != null) factorEngine.resetRunCaches();
        if (sectorHeatService != null) sectorHeatService.resetRunCaches();
    }

    @Override
    public String strategyId() { return strategy.strategyId(); }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash) {
        List<StockScore> ranked;
        if (scoreCacheDate == null || tradingDaysBetween(scoreCacheDate, date) >= scoreRefreshInterval) {
            ranked = computeScoresAsOf(date);
            LOG.info("ScoringSignal: scored {} stocks for {}", ranked.size(), date);
            scoreCacheDate = date;
            scoreCache = ranked;
        } else {
            ranked = scoreCache;
        }

        // 每日: 持仓股实时评分 — 全市场每周刷新之间, 用当日因子重算持仓分数,
        // 让双确认出场(峰值回撤+动量分)使用最新趋势信号而非缓存旧值。
        if (heldDailyScoring && customProfile == null && scoreCacheDate != null && !holdings.isEmpty()) {
            ranked = refreshHeldScores(ranked, holdings, date);
        }

        var orders = strategy.evaluate(date, snapshot, holdings, availableCash, ranked);
        if (counterStrikeBuyBack && !holdings.isEmpty()) {
            orders = concat(orders, detectCounterStrikeBuyBacks(holdings, date, orders));
        }
        if (weeklyTrendConfirm && strategy.weeklyTrendConfirm() && !holdings.isEmpty()) {
            orders = concat(orders, detectWeeklyTrendBreak(orders, holdings, date));
        }
        return orders;
    }

    /** 减半观察仓的多头逆击回补信号 — 最近20根K线内出现阻击/突击型逆击即回补。 */
    private List<Order> detectCounterStrikeBuyBacks(List<Position> holdings, LocalDate asOf,
                                                    List<Order> existing) {
        var orders = new ArrayList<Order>();
        for (var pos : holdings) {
            if (pos.trailingReducedShares() <= 0) continue; // 仅减半观察仓
            if (hasExitFor(existing, pos.code())) continue;
            try {
                var bars = klineStore.query(pos.code(), Market.CN, KLineStore.Period.DAILY,
                    asOf.minusDays(150), asOf, KLineStore.ADJUST_QFQ, asOf); // V2 PIT 锚定
                if (bars.size() < 60) continue;
                var result = COUNTER_STRIKE.detect(bars);
                if (result.hasActiveSignal()
                        && result.latestSignal().type() != CounterStrikeDetector.StrikeType.BEARISH
                        && weeklyTrendRestored(weeklyBars(pos.code(), asOf))) {
                    orders.add(new Order.Adjust(pos.code(), AdjustType.BUY_BACK, 0,
                        String.format("逆击回补 %s", result.latestSignal().description())));
                }
            } catch (RuntimeException e) {
                if (e instanceof KLineStore.AdjustmentMismatchException
                    || e instanceof KLineStore.FactorCoverageException) throw e;
                /* 单股检测失败不阻塞 */
            } catch (Exception ignored) { /* 单股检测失败不阻塞 */ }
        }
        return orders;
    }

    /**
     * 周K趋势清仓 — 盈利持仓周K收盘跌破5周均线(周线趋势破坏)即全部清仓。
     * 用周K判断"趋势还在", 过滤日线噪音; 可替代纯价格回撤清仓。
     *
     * <p>仅对声明了周K趋势确认的策略生效(动量默认开启; 价值/GARP 为基本面/成长
     * 回归, 周线噪音会造成微利反复进出, 实测 GARP 85 次"周K破位→重进"循环)。
     */
    private List<Order> detectWeeklyTrendBreak(List<Order> existing, List<Position> holdings,
                                                LocalDate asOf) {
        var orders = new ArrayList<Order>();
        for (var pos : holdings) {
            if (pos.peakPrice() <= pos.avgCost()) continue; // 仅盈利持仓
            if (hasExitFor(existing, pos.code())) continue;
            try {
                var weekly = weeklyBars(pos.code(), asOf);
                if (weeklyTrendBroken(weekly)) {
                    double ma5 = weeklyMa5(weekly);
                    orders.add(new Order.Exit(pos.code(), ExitReason.TAKE_PROFIT,
                        String.format("周K破位 收%.2f<MA5%.2f",
                            weekly.get(weekly.size() - 1).close().doubleValue(),
                            ma5)));
                }
            } catch (RuntimeException e) {
                if (e instanceof KLineStore.AdjustmentMismatchException
                    || e instanceof KLineStore.FactorCoverageException) throw e;
                /* 单股检测失败不阻塞 */
            } catch (Exception ignored) { /* 单股检测失败不阻塞 */ }
        }
        return orders;
    }

    private List<KLineBar> weeklyBars(String code, LocalDate asOf) {
        return klineStore.query(code, Market.CN, KLineStore.Period.WEEKLY,
            asOf.minusDays(250), asOf, KLineStore.ADJUST_QFQ, asOf); // V2 PIT 锚定
    }

    /** 周K趋势破坏: 最新周收盘 < 5周均线(需至少6根周K)。 */
    public static boolean weeklyTrendBroken(List<KLineBar> weekly) {
        if (weekly == null || weekly.size() < 6) return false;
        return weekly.get(weekly.size() - 1).close().doubleValue() < weeklyMa5(weekly);
    }

    /** 周K趋势恢复: 最新周收盘 > 5周均线(需至少6根周K)。 */
    public static boolean weeklyTrendRestored(List<KLineBar> weekly) {
        if (weekly == null || weekly.size() < 6) return false;
        return weekly.get(weekly.size() - 1).close().doubleValue() > weeklyMa5(weekly);
    }

    private static double weeklyMa5(List<KLineBar> weekly) {
        var closes = weekly.subList(weekly.size() - 5, weekly.size());
        double sum = 0;
        for (var b : closes) sum += b.close().doubleValue();
        return sum / 5;
    }

    private static boolean hasExitFor(List<Order> orders, String code) {
        for (var o : orders) {
            if (o instanceof Order.Exit e && e.code().equals(code)) return true;
        }
        return false;
    }

    private static <T> List<T> concat(List<T> a, List<T> b) {
        var out = new ArrayList<T>(a.size() + b.size());
        out.addAll(a);
        out.addAll(b);
        return out;
    }

    /** 持仓股每日实时评分 — 只重算当前持仓并替换全市场缓存中的旧分。 */
    private List<StockScore> refreshHeldScores(List<StockScore> ranked,
                                                List<Position> holdings, LocalDate asOf) {
        var out = new ArrayList<>(ranked);
        var indMap = industryHistory != null && asOf != null
            ? industryHistory.snapshotAt(asOf) : Map.<String, String>of();
        for (var pos : holdings) {
            try {
                var identity = stockInfoIndex.getIdentity(pos.code(), asOf);
                if (identity == null) continue;
                var factors = factorEngine.compute(identity, asOf);
                if (factors.available() < 3) continue;
                var ss = StockScore.fromFactors(pos.code(), identity.name(),
                    industryOf(identity, asOf, indMap), factors);
                for (int i = 0; i < out.size(); i++) {
                    if (out.get(i).code().equals(pos.code())) {
                        out.set(i, ss);
                        break;
                    }
                }
            } catch (RuntimeException e) {
                if (e instanceof KLineStore.AdjustmentMismatchException
                    || e instanceof KLineStore.FactorCoverageException) throw e;
                /* 单股评分失败不阻塞 */
            } catch (Exception ignored) { /* 单股评分失败不阻塞 */ }
        }
        return out;
    }

    /** 当前策略的评分刷新间隔（交易日）。 */
    public int scoreRefreshInterval() { return scoreRefreshInterval; }

    /**
     * 回测前预构建因子面板：普通单策略回测原本逐日 {@code ensurePanel}，每天重载
     * 400 日全市场 K 线；这里改走滚动批量 {@link BatchFactorPipeline#ensurePanels}。
     *
     * <p>只预构建真正需要评分的日期。{@code evaluate} 的刷新条件是
     * {@code tradingDaysBetween(prev, date) >= interval}（含首尾），因此下一次刷新
     * 在 {@code index + interval - 1}，这里必须同口径；否则大部分评分日仍会懒构建。
     * {@code heldDailyScoring} 的逐日重评走 FactorEngine，不消费面板，不能把预热步长改成 1。
     *
     * <p>面板未启用/构建失败时返回 0，调用方仍走实时路径；单日失败绝不让整轮回测失败。
     */
    public int warmPanels(LocalDate start, LocalDate end) {
        if (customProfile != null || batchPipeline == null || !batchPipeline.panelEnabled()
                || start == null || end == null || end.isBefore(start)) {
            return 0;
        }
        var dates = warmDates(start, end, scoreRefreshInterval);
        long t0 = System.nanoTime();
        int built;
        try {
            built = batchPipeline.ensurePanels(dates, publishLagDays, null);
        } catch (RuntimeException e) {
            LOG.warn("FactorPanel: warm failed after partial build — 回退实时路径: {}",
                e.getMessage());
            return 0;
        }
        long ms = (System.nanoTime() - t0) / 1_000_000;
        LOG.info("FactorPanel: warm {} scoring dates ({} built) in {}ms", dates.size(), built, ms);
        return built;
    }

    /**
     * 预热日期与 {@link #evaluate} 的刷新口径对齐：区间计数含首尾，故步长
     * {@code interval - 1}。包可见便于单测直接验证，不启动回测。
     */
    static List<LocalDate> warmDates(LocalDate start, LocalDate end, int interval) {
        int step = Math.max(1, interval - 1);
        var dates = new ArrayList<LocalDate>();
        int tradingIndex = 0;
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            if (!TradingCalendar.isTradingDay(d, Market.CN)) continue;
            if (tradingIndex++ % step == 0) dates.add(d);
        }
        return dates;
    }

    private static int tradingDaysBetween(LocalDate from, LocalDate to) {
        int count = 0;
        LocalDate d = from;
        while (!d.isAfter(to)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) count++;
            d = d.plusDays(1);
        }
        return count;
    }

    // ═══════════════════════════════════════════════════════════════
    // 评分（多因子引擎统一入口）
    // ═══════════════════════════════════════════════════════════════

    private List<StockScore> computeScoresAsOf(LocalDate asOf) {
        if (customProfile != null) return computeCustomScoresAsOf(asOf);
        var sid = strategy.strategyId();
        // 权重指纹 + 数据修订号进文件名：改标定/权重或回填/导入 bump 数据修订后，
        // 都不能命中旧排名（只带权重指纹会把新 K 线/财报与旧评分混用）。
        var profileFp = ScoringProfile.fromId(sid).cacheFingerprint();
        var dataRev = com.jujin.harness.kernel.FactorPanelRevision.current(
            com.jujin.harness.kernel.DataLayout.runtimeDir());
        String calFp = com.jujin.harness.market.CalibrationSettings
            .fingerprint("value.", "aigu.", "collect.");
        var universeCodes = stockInfoIndex.allCnCodes(asOf);
        String universeFp = stockInfoIndex.universeFingerprint(asOf);
        String taxFp = taxonomyFingerprint(asOf);
        Path cacheFile = scoreCacheDir().resolve(
            sid + "_" + SCORE_CACHE_VERSION + "_" + profileFp + "_" + calFp + "_" + dataRev
                + "_u" + universeFp + "_tax" + taxFp + "_lag" + publishLagDays + "_" + asOf
                + ".jsonl");
        String cacheVariant = calFp + "_" + dataRev + "_u" + universeFp
            + "_tax" + taxFp + "_lag" + publishLagDays;

        // 1. 持久化缓存优先: 分析层 Parquet（输出数据集新鲜度通过时）→ JSONL 文件回退
        var cached = loadScoreCacheFromAnalytics(sid, SCORE_CACHE_VERSION, profileFp,
            cacheVariant, asOf);
        if (cached == null || cached.isEmpty()) {
            cached = Files.exists(cacheFile) ? loadScoreCache(cacheFile) : List.of();
        }
        if (!cached.isEmpty()) {
            // Cache JSONL preserves generation order, but Parquet rows have no SQL ORDER BY.
            // Re-establish the same ranking contract (composite desc, code asc) on both.
            cached = cached.stream()
                .sorted(java.util.Comparator
                    .comparingDouble((StockScore s) -> s.compositeFor(sid)).reversed()
                    .thenComparing(StockScore::code))
                .toList();
            LOG.debug("Score cache hit: {} stocks for {}@{}", cached.size(), sid, asOf);
            if (LOG.isInfoEnabled()) {
                String top = cached.subList(0, Math.min(10, cached.size())).stream()
                    .map(s -> String.format("%s(%s)=%.1f", s.code(), s.name(),
                        s.compositeFor(sid)))
                    .collect(Collectors.joining(", "));
                LOG.info("选股@{} 策略[{}] 缓存命中 {}只, Top10: {}", asOf, sid, cached.size(), top);
            }
            return cached;
        }

        // P1：旧版评分缓存没有权重指纹，无法证明与当前权重的同一性——不再迁移复用，
        // 宁可重算一次，也不能把旧排名带进新权重（缓存文件名已带 profileFp）。

        // 2. 批量管道快速路径（如果可用）
        // 信任门槛: CN 全市场 ~5200 只, 健康批量覆盖 700+; 基本面数据退化时批量只剩
        // 117-164 只(门禁缺数据误杀) — 混入缓存会造成新旧日期评分口径断裂, 必须回退序列路径。
        if (batchPipeline != null) {
            var scored = batchPipeline.computeAsOf(asOf, ScoringProfile.fromId(strategy.strategyId()), publishLagDays);
            // 覆盖率判据用"门禁前可用数"：资产类别门禁（价值类画像）会刻意把池子收窄，
            // 用门禁后的数量对比 400 会把正常情况误判成数据退化并回退到串行路径。
            int coverage = Math.max(scored.size(), batchPipeline.lastGatePassCount());
            if (coverage >= MIN_BATCH_COVERAGE) {
                LOG.info("BatchFactor: {} stocks scored via batch pipeline", scored.size());
                var result = scored.stream().map(Map.Entry::getKey).toList();
                // 持久化到磁盘缓存
                saveScoreCache(cacheFile, result);
                return result;
            }
            LOG.warn("BatchFactor: only {} results ({} gate-passed, <{}), falling back to sequential — fundamentals coverage degraded?",
                scored.size(), coverage, MIN_BATCH_COVERAGE);
        }

        // 3. 缓存与批量管道均不可用 — 从 FactorEngine 实时计算（时点宇宙成员）
        var codes = universeCodes;
        var scored = new ArrayList<Map.Entry<StockScore, Double>>();

        // 单轮评分缓存: 避免门禁+FactorEngine重复查询同一份H2基本面
        var fundCache = new HashMap<String, List<String>>();

        int total = 0, noId = 0, st = 0, bseExcluded = 0,
            illiquid = 0, gateFail = 0, factorFail = 0, classFail = 0;
        var serialIndMap = industryHistory != null && asOf != null
            ? industryHistory.snapshotAt(asOf) : Map.<String, String>of();

        for (String code : codes) {
            try {
                total++;
                var identity = stockInfoIndex.getIdentity(code, asOf);
                if (identity == null) { noId++; continue; }
                if (strategy.excludeBse() && UniverseFilter.isBseCode(code)) {
                    bseExcluded++;
                    continue;
                }
                if (UniverseFilter.isStStock(identity.name())) { st++; continue; }
                if (!UniverseFilter.isLiquid(code, asOf, klineStore)) { illiquid++; continue; }

                // 预取基本面(全策略共用,门禁+因子计算各取所需)
                List<String> fundLines = fundCache.computeIfAbsent(code,
                    k -> finDataStore.queryHistory(k, asOf, publishLagDays, 16));

                // 策略专属门禁(质量/规模等)
                if (!strategy.gatesPass(fundLines)) { gateFail++; continue; }

                StockFactors factors = factorEngine.compute(identity, asOf, fundLines);

                // 质量闸门
                if (factors.available() < 3) { factorFail++; continue; }

                // 资产类别门禁（价值/成长/形态各自的"标的长什么样"）
                if (!strategy.factorsPass(factors)) { classFail++; continue; }

                double custom = strategy.score(factors);

                var ss = StockScore.fromFactors(code, identity.name(),
                    industryOf(identity, asOf, serialIndMap), factors);

                scored.add(new AbstractMap.SimpleEntry<>(ss, custom));
            } catch (RuntimeException e) {
                if (e instanceof KLineStore.AdjustmentMismatchException
                    || e instanceof KLineStore.FactorCoverageException) {
                    throw e;  // PIT 数据错误不得被 per-code skip 吞掉
                }
            } catch (Exception e) { /* skip */ }
        }

        // 跨行业标准化: 同行业内的PE/PB才有可比性
        if (strategy.applyIndustryNormalization()) {
            applyIndustryNormalization(scored, asOf);
        }
        scored.sort(java.util.Comparator
            .comparingDouble((Map.Entry<StockScore, Double> e) -> e.getValue()).reversed()
            .thenComparing(e -> e.getKey().code()));

        LOG.info("ScoreFilter: total={} noId={} st={} bseExcluded={} illiquid={} gateFail={} factorFail={} classFail={} scored={}",
            total, noId, st, bseExcluded, illiquid, gateFail, factorFail, classFail, scored.size());

        if (LOG.isInfoEnabled() && !scored.isEmpty()) {
            String top = scored.stream().limit(10)
                .map(en -> String.format("%s(%s)=%.1f", en.getKey().code(),
                    en.getKey().name(), en.getValue()))
                .collect(Collectors.joining(", "));
            LOG.info("选股@{} 策略[{}] 全市场{}只评分完成, Top10(综合分): {}",
                asOf, sid, scored.size(), top);
        }

        var result = scored.stream().map(Map.Entry::getKey).toList();

        // 4. 写入持久化缓存 — 旧日期永不变化, 后续回测直接复用
        saveScoreCache(cacheFile, result);

        return result;
    }

    /** 自定义画像评分：asOf 当日 custom 面板 + profile 权重；缓存 key 隔离全维度。 */
    private List<StockScore> computeCustomScoresAsOf(LocalDate asOf) {
        var sid = strategy.strategyId();
        var dataRev = com.jujin.harness.kernel.FactorPanelRevision.current(
            com.jujin.harness.kernel.DataLayout.runtimeDir());
        if (customScorer == null || customPanels == null) {
            throw new IllegalStateException("自定义画像缺少 scorer/panels");
        }
        var codes = stockInfoIndex.allCnCodes(asOf);
        var fps = new LinkedHashMap<String, String>();
        var refs = customProfile.weights().keySet().stream()
            .filter(k -> k.startsWith("custom:")).sorted().toList();
        for (String ref : refs) {
            var key = customPanels.key(ref, customRefParams.getOrDefault(ref, Map.of()), "CN");
            fps.put(ref, key.version() + "|" + key.sourceHash() + "|" + key.dslVersion()
                + "|" + key.fieldRegistry() + "|" + key.paramsHash() + "|" + key.universe()
                + "|" + key.dataRevision());
        }
        String calFp = com.jujin.harness.market.CalibrationSettings
            .fingerprint("value.", "aigu.", "collect.");
        String cacheKey = CustomBacktestScoreService.cacheKey(
            customProfile, fps, customRefParams, "CN", codes, 0, asOf, dataRev)
            + "|v=" + SCORE_CACHE_VERSION + "|cal=" + calFp
            + "|u=" + stockInfoIndex.universeFingerprint(asOf)
            + "|tax=" + taxonomyFingerprint(asOf)
            + "|lag=" + publishLagDays
            // excludeBse is strategy-specific (value=true vs momentum=false): the
            // same profile+universe must not share a cache across strategies.
            + "|sid=" + sid;
        Path cacheFile = scoreCacheDir().resolve("custom")
            .resolve(SCORE_CACHE_VERSION + "_" + sha256Hex(cacheKey) + ".jsonl");
        if (Files.exists(cacheFile)) {
            var cached = loadScoreCache(cacheFile);
            if (!cached.isEmpty()) {
                LOG.debug("Custom score cache hit: {} stocks for {}@{}", cached.size(), sid, asOf);
                return cached;
            }
        }
        CustomBacktestScoreService.CodeFactors codeFactors = (code, date) -> {
            try {
                var identity = stockInfoIndex.getIdentity(code, date);
                if (identity == null) return null;
                if (UniverseFilter.isStStock(identity.name())) return null;
                if (strategy.excludeBse() && UniverseFilter.isBseCode(code)) return null;
                var bars = klineStore.query(code, Market.CN, KLineStore.Period.DAILY,
                    date.minusDays(400), date, KLineStore.ADJUST_QFQ, date);
                if (!UniverseFilter.isLiquid(code, date, bars)) return null;
                var fundLines = finDataStore.queryHistory(code, date, publishLagDays, 16);
                return factorEngine.compute(identity, date, bars, fundLines);
            } catch (RuntimeException e) {
                // PIT 数据错误（存量 QFQ/HFQ 无法重锚/因子覆盖不足）必须上抛，不静默丢股票
                if (e instanceof KLineStore.AdjustmentMismatchException
                    || e instanceof KLineStore.FactorCoverageException) {
                    throw e;
                }
                return null;
            }
        };
        var rows = CustomBacktestScoreService.scoreAsOf(
            new CustomBacktestScoreService.BacktestScoreRequest(
                asOf, customProfile, codes, "CN",
                new LinkedHashMap<String, Object>(customRefParams), 0),
            codeFactors, customScorer, customPanels);
        var result = rows.stream().map(r -> {
            double s = r.score();
            // 自定义画像只有一个综合分：写入所有策略维度，兼容任意 TradingStrategy 的 compositeFor。
            return new StockScore(r.code(), r.name(), "",
                s, s, s, s, s, s, s, s, s, s, s, Map.of(),
                Map.of(sid, r.coverage()),
                Map.of(sid, r.missing()), Map.of());
        }).toList();
        saveScoreCache(cacheFile, result);
        LOG.info("CustomScore: {} stocks scored for {}@{}", result.size(), sid, asOf);
        return result;
    }

    /** 行业/概念分类历史指纹：industryHistory asOf 快照 + FactorEngine 统一瞬时输入指纹。 */
    private String taxonomyFingerprint(LocalDate asOf) {
        String indPart = "none";
        if (industryHistory != null && asOf != null) {
            try {
                var snap = industryHistory.snapshotAt(asOf);
                var entries = new java.util.ArrayList<>(snap.entrySet());
                entries.sort(java.util.Map.Entry.comparingByKey());
                var sb = new StringBuilder();
                for (var e : entries) {
                    sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
                }
                indPart = sha256Hex(sb.toString()).substring(0, 12);
            } catch (RuntimeException e) {
                indPart = "error";
            }
        }
        String sectorTax = sectorHeatService == null ? "none"
            : sectorHeatService.taxonomyFingerprint(asOf);
        String dataPart = factorEngine != null
            ? factorEngine.transientDataFingerprint(asOf) : "none";
        String inputPart = sha256Hex(sectorTax + "|" + dataPart).substring(0, 12);
        return sha256Hex(indPart + "|" + inputPart).substring(0, 12);
    }

    private static String sha256Hex(String text) {
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(text.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 分数缓存 I/O
    // ═══════════════════════════════════════════════════════════════

    /** 从分析层 score_cache Parquet 读取评分缓存；数据集不可用/无行返回 null（调用方回退 JSONL）。 */
    static List<StockScore> loadScoreCacheFromAnalytics(String strategyId, String cacheVersion,
                                                        String profileFp, String cacheVariant,
                                                        LocalDate asOf) {
        var reader = DuckDbAnalyticsReader.fromEnvironment();
        if (reader == null) return null;
        try {
            var rows = reader.scoreCacheRows(strategyId, cacheVersion, profileFp,
                cacheVariant, asOf);
            if (rows == null || rows.isEmpty()) return null;
            var out = new ArrayList<StockScore>(rows.size());
            for (var r : rows) {
                var valuationFactors = new java.util.EnumMap<Factor, Double>(Factor.class);
                for (var e : r.valuationFactors().entrySet()) {
                    try {
                        if (e.getValue() != null) {
                            valuationFactors.put(Factor.valueOf(e.getKey()), e.getValue());
                        }
                    } catch (IllegalArgumentException ignored) { }
                }
                out.add(new StockScore(r.code(), r.name(), r.industry(),
                    r.techScore(), r.fundamentalScore(), r.sentimentScore(), r.flowScore(),
                    r.valueScore(), r.momentumScore(), r.garpScore(), r.valuationScore(),
                    r.roadmapStage(), r.aiguScore(), r.entryTimingScore(),
                    valuationFactors, r.scoreCoverage(), r.missingFactors(),
                    r.factorContributions()));
            }
            return out;
        } catch (Exception e) {
            LOG.warn("Failed to load analytics score cache {}@{}: {}", strategyId, asOf,
                e.getMessage());
            return null;
        }
    }

    private static List<StockScore> loadScoreCache(Path file) {
        try {
            var scores = new ArrayList<StockScore>();
            final List<String> CORE = List.of("techScore", "fundamentalScore", "sentimentScore",
                "flowScore", "valueScore", "momentumScore", "garpScore", "valuationScore",
                "aiguScore");
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                var o = JsonUtils.parseObject(line);
                if (o == null) throw new IllegalArgumentException("空 JSON");
                if (!(o.get("code") instanceof String codeStr) || codeStr.isBlank()) {
                    throw new IllegalArgumentException("code 缺失或非字符串");
                }
                for (String ck : CORE) {
                    Object cv = o.get(ck);
                    if (!(cv instanceof Number cn) || !Double.isFinite(cn.doubleValue())) {
                        throw new IllegalArgumentException("核心分字段缺失/非数字: " + ck);
                    }
                }
                for (String ok : List.of("roadmapStage", "entryTimingScore")) {
                    Object ov = o.get(ok);
                    if (ov != null && (!(ov instanceof Number on)
                            || !Double.isFinite(on.doubleValue()))) {
                        throw new IllegalArgumentException(ok + " 非有限数字");
                    }
                }
                var ss = StockScore.fromJson(o);
                if (ss == null) throw new IllegalArgumentException("StockScore 解析为空");
                scores.add(ss);
            }
            return scores;
        } catch (IOException | RuntimeException e) {
            // 坏 JSON/类型错误等损坏缓存：WARN 并视为未命中（调用方会重算），不炸整轮回测
            LOG.warn("Failed to load score cache {}: {}", file, e.getMessage());
            return List.of();
        }
    }

    private static void saveScoreCache(Path file, List<StockScore> scores) {
        try {
            Files.createDirectories(file.getParent());
            var sb = new StringBuilder();
            for (var s : scores) {
                sb.append(JsonUtils.toJson(s.toJson())).append('\n');
            }
            com.jujin.harness.kernel.AtomicWrite.write(file, sb.toString());
        } catch (IOException e) {
            LOG.warn("Failed to save score cache {}: {}", file, e.getMessage());
        }
    }

    private static double strictDbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        Object v = o.get(k);
        if (v == null) return 0;
        if (!(v instanceof Number n) || !Double.isFinite(n.doubleValue())) {
            throw new IllegalArgumentException(k + " 非有限数字");
        }
        return n.doubleValue();
    }

    private static double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        Object v = o.get(k);
        if (v == null) return 0;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return 0; }
    }

    /** 价值型: 行业内PE/PB标准化 — 银行5x和芯片50x不可直接比较（与批量管线共用实现）。 */
    private void applyIndustryNormalization(ArrayList<Map.Entry<StockScore, Double>> scored,
                                            LocalDate asOf) {
        var normalized = com.jujin.harness.strategy.IndustryScoreNormalizer.normalize(scored,
            code -> sectorHeatService.getConceptTags(code, asOf));
        scored.clear();
        scored.addAll(normalized);
    }

    private String industryOf(StockIdentity id, LocalDate asOf) {
        if (industryHistory == null || id == null || asOf == null) return "";
        try {
            String ind = industryHistory.industryAt(id.code(), asOf);
            return ind == null ? "" : ind;
        } catch (Exception e) { return ""; }
    }

    private String industryOf(StockIdentity id, LocalDate asOf, Map<String, String> snapshot) {
        if (industryHistory == null || id == null || asOf == null) return "";
        if (snapshot != null) {
            String ind = snapshot.get(id.code());
            return ind == null ? "" : ind;
        }
        return industryOf(id, asOf);
    }

}
