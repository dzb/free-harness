package com.jujin.harness.strategy.adapter;

import com.jujin.harness.backtest.engine.KLineCacheManager;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.market.IndexCode;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.market.indicator.DistributionDayDetector;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.harness.strategy.TimingScoreUtil;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 默认市场数据实现 — 基于 KLineStore + SectorHeatService + TradingCalendar。
 *
 * <p>每次 snapshot() 调用会读取 K 线文件获取当日收盘价，结果缓存在
 * 回测生命周期内以避免重复读取。
 *
 * <p>基准指数走独立 {@link IndexKLineStore}（带前缀的指数命名空间），
 * 与个股 K 线彻底隔离。
 */
public final class KLineMarketDataAccess implements MarketDataAccess {

    private static final Logger LOG = LoggerFactory.getLogger(KLineMarketDataAccess.class);
    /** 每日快照预填上限；可设 0 改为完全惰性加载（snapshot.price 会回退查询）。 */
    private static final int SNAPSHOT_PRELOAD_LIMIT =
        Math.max(0, Integer.getInteger("harness.backtest.snapshot.preload", 1000));

    private final KLineStore klineStore;
    private final IndexKLineStore indexStore;
    @com.jujin.freeway.ioc.annotation.Inject
    private com.jujin.harness.market.store.CorporateEventStore corporateEventStore;
    private final StockInfoIndex stockInfoIndex;
    private final SectorHeatService sectorHeatService;

    // 回测生命周期缓存: date → snapshot (实例级，轻量)
    private final Map<LocalDate, MarketSnapshot> snapshotCache = new ConcurrentHashMap<>();
    // 空 K 线缓存只重试一次/股/轮：容忍瞬时空结果，又不把缺口打成逐日全量查询。
    private final Set<String> emptyCacheRetried = ConcurrentHashMap.newKeySet();
    // 执行/NAV 用 raw；量价判定继续用 KLineCacheManager 的 QFQ 缓存。
    private final Map<String, List<KLineBar>> executionCache = new ConcurrentHashMap<>();

    /** 基准指数窗口缓存：同一日期/相邻回溯日复用一次查询（B6）。 */
    private final Map<String, BenchmarkWindow> benchmarkWindows = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger benchmarkWindowQueries =
        new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger benchmarkWindowRows =
        new java.util.concurrent.atomic.AtomicInteger();
    private final com.jujin.harness.market.minute.MinuteStore minuteStore =
        com.jujin.harness.market.minute.MinuteStore.fromEnvironment();
    /** code@date → 成交时间；同一回测内多笔订单复用，避免重复解压分钟文件。 */
    private final Map<String, FillTime> fillTimeCache = new ConcurrentHashMap<>();
    private final String benchmarkCode;

    private record BenchmarkWindow(LocalDate anchor, List<KLineBar> bars) {}

    @Inject
    public KLineMarketDataAccess(KLineStore klineStore, IndexKLineStore indexStore,
                                  StockInfoIndex stockInfoIndex,
                                  SectorHeatService sectorHeatService) {
        this(klineStore, indexStore, stockInfoIndex, sectorHeatService, IndexCode.DEFAULT_BENCHMARK);
    }

    public KLineMarketDataAccess(KLineStore klineStore, IndexKLineStore indexStore,
                                  StockInfoIndex stockInfoIndex,
                                  SectorHeatService sectorHeatService, String benchmarkCode) {
        this.klineStore = klineStore;
        this.indexStore = indexStore;
        this.stockInfoIndex = stockInfoIndex;
        this.sectorHeatService = sectorHeatService;
        this.benchmarkCode = IndexCode.normalize(benchmarkCode);
    }

    /** 复权因子覆盖起点 — 回测启动前校验，避免因子缺口被吞成"空宇宙"。 */
    public java.util.Optional<LocalDate> factorCoverageStart() {
        return klineStore.factorCoverageStart();
    }

    /** 逐股因子覆盖 — 随回测结果返回，提示哪些股票会被跳过/剔除。 */
    public com.jujin.harness.market.service.FactorCoverage factorCoverage(
            LocalDate start, LocalDate end) {
        return klineStore.factorCoverage(start, 460);
    }

    /** 每轮回测开跑前由引擎调用：丢弃全部派生缓存，跨运行零残留。 */
    @Override
    public void resetRunCaches() {
        snapshotCache.clear();
        emptyCacheRetried.clear();
        executionCache.clear();
        KLineCacheManager.clear();
        benchmarkWindows.clear();
        fillTimeCache.clear();
    }

    @Override
    public boolean corporateEventSourceAvailable() {
        return corporateEventStore != null;
    }

    @Override
    public com.jujin.harness.market.store.CorporateEventStore.Coverage corporateEventCoverage(
            String code, com.jujin.harness.market.Market market) {
        return corporateEventStore == null
            ? com.jujin.harness.market.store.CorporateEventStore.Coverage.UNKNOWN
            : corporateEventStore.coverage(code, market);
    }

    @Override
    public String snapshotBenchmarkCode() {
        return benchmarkCode;
    }

    @Override
    public FillTime fillTime(String code, java.time.LocalDate date) {
        String key = code + "@" + date;
        var cached = fillTimeCache.get(key);
        if (cached != null) return cached;
        try {
            for (var period : new com.jujin.harness.market.minute.MinutePeriod[]{
                    com.jujin.harness.market.minute.MinutePeriod.M1,
                    com.jujin.harness.market.minute.MinutePeriod.M5}) {
                var bars = minuteStore.load(code, period, date);
                if (!bars.isEmpty()) {
                    var hit = new FillTime(date.atTime(bars.get(0).time()),
                        "MINUTE_" + period.key().toUpperCase());
                    fillTimeCache.put(key, hit);
                    return hit;
                }
            }
        } catch (Exception e) {
            LOG.debug("Minute fill time unavailable for {}@{}: {}", code, date, e.getMessage());
        }
        var fallback = new FillTime(date.atTime(9, 30), "MODEL_OPEN");
        fillTimeCache.put(key, fallback);
        return fallback;
    }

    @Override
    public java.util.Map<String, Object> metrics() {
        return java.util.Map.of(
            "benchmarkWindowQueries", benchmarkWindowQueries.get(),
            "benchmarkWindowRows", benchmarkWindowRows.get(),
            "snapshotCacheSize", snapshotCache.size(),
            "snapshotPreloadLimit", SNAPSHOT_PRELOAD_LIMIT,
            "fillTimeCacheSize", fillTimeCache.size());
    }

    @Override
    public List<com.jujin.harness.market.store.CorporateEventStore.CorporateEvent> corporateEvents(
            String code, Market market, LocalDate date) {
        if (corporateEventStore == null || code == null || date == null) return List.of();
        try {
            return corporateEventStore.events(code, market).stream()
                .filter(e -> date.equals(e.exDate())).toList();
        } catch (RuntimeException e) {
            LOG.warn("Corporate events unavailable for {}: {}", code, e.getMessage());
            return List.of();
        }
    }

    @Override
    public MarketSnapshot snapshot(LocalDate date, Market market) {
        var cached = snapshotCache.get(date);
        if (cached != null) return cached;

        // 预加载候选池股票价格（策略通常从TopN中选股，1000只覆盖合理宽度）
        double benchChange = benchmarkChange(date, market);
        var prices = new HashMap<String, Double>();
        var suspensions = new HashMap<String, Boolean>();
        var topCodes = stockInfoIndex.allCnCodes().stream()
            .limit(SNAPSHOT_PRELOAD_LIMIT).toList();
        for (String code : topCodes) {
            double price = getCachedClosePrice(code, market, date);
            if (price > 0) prices.put(code, price);
            // 停牌判定用 exact-day bar：当日无 bar（价格回溯到旧收盘）也算停牌，broker 拒绝交易
            boolean suspended = price <= 0 || !hasBarOn(code, market, date);
            suspensions.put(code, suspended);
        }

        // 择时分 + 60日回撤: 对基准指数做技术分析
        double timingScore = computeTimingScore(date, market);
        double drawdown60d = computeBenchmarkDrawdown(date, market);

        // 板块热度: 加载当前最新的板块涨跌数据
        Map<String, Double> sectorHeat = loadSectorHeat(date);

        // 趋势研判: 基于200日均线的大周期方向 (MOMENTUM择时空仓用)
        int regime = computeTrendRegime(date, market);
        int monthlyPhase = computeMonthlyPhase(date, market);
        var snapshot = new MarketSnapshot(date, market, prices,
            sectorHeat, suspensions, benchChange, 0.0, timingScore, drawdown60d, regime, this,
            code -> sectorHeatService.getConceptTags(code, date), monthlyPhase);
        // 只保留最近两个交易日：快照含上千只价格/停牌标记，按日期无限保留会在
        // 长回测里积累内存；顺序回测最多需要当日与前一交易日。
        snapshotCache.keySet().removeIf(d -> d.isBefore(date.minusDays(1)));
        snapshotCache.put(date, snapshot);
        return snapshot;
    }

    @Override
    public boolean hasBarOn(String code, Market market, LocalDate date) {
        var bars = executionCache.get(code);
        if (bars == null || bars.isEmpty()
            || date.isBefore(bars.get(0).date()) || date.isAfter(bars.get(bars.size() - 1).date())) {
            var loaded = rawQuery(code, market, date.minusDays(460),
                date.plusDays(CACHE_AHEAD_DAYS));
            if (loaded != null && !loaded.isEmpty()) {
                bars = loaded;
                executionCache.put(code, bars);
            }
        }
        if (bars != null) {
            for (var b : bars) {
                if (b.date().equals(date)) return b.volume() > 0;
            }
        }
        return false;
    }

    @Override
    public double volume(String code, Market market, LocalDate date) {
        var bars = executionCache.get(code);
        if (bars == null || bars.isEmpty() || date.isBefore(bars.get(0).date())
            || date.isAfter(bars.get(bars.size() - 1).date())) {
            var loaded = rawQuery(code, market, date.minusDays(460),
                date.plusDays(CACHE_AHEAD_DAYS));
            if (loaded != null && !loaded.isEmpty()) {
                bars = loaded;
                executionCache.put(code, bars);
            }
        }
        if (bars != null) {
            for (var b : bars) {
                if (b.date().equals(date)) {
                    // 库内 canonical 量单位为手(非688)/股(688)；MarketDataAccess.volume 合约=股
                    return (double) com.jujin.harness.market.normalize.Canonical
                        .toShares(code, b.volume());
                }
            }
        }
        return 0.0;
    }

    @Override
    public String stockName(String code, Market market, LocalDate date) {
        if (stockInfoIndex == null) return null;
        var id = stockInfoIndex.getIdentity(code, date);
        return id != null ? id.name() : null;
    }

    @Override
    public boolean isNewListing(String code, Market market, LocalDate date) {
        // 保守关闭新股无涨跌幅豁免：当前无可靠上市日期数据源；仅凭首笔 K 线会把约 2600+ 只
        // 老股（数据起点晚于市场最早日）误判为新股。待接入真实上市日数据源后再启用。
        return false;
    }

    @Override
    public OptionalDouble closingPrice(String code, Market market, LocalDate date) {
        double p = getCachedClosePrice(code, market, date);
        return p > 0 ? OptionalDouble.of(p) : OptionalDouble.empty();
    }

    @Override
    public OptionalDouble openPrice(String code, Market market, LocalDate date) {
        // 先查缓存, 确保缓存覆盖目标日期(类似 getCachedClosePrice 的越界重载)
        var bars = executionCache.get(code);
        if (bars == null || bars.isEmpty() || date.isBefore(bars.get(0).date())
            || date.isAfter(bars.get(bars.size() - 1).date())) {
            bars = rawQuery(code, market, date.minusDays(460),
                date.plusDays(CACHE_AHEAD_DAYS)); // 执行/NAV 用 raw，QFQ 只用于信号
            if (bars != null && !bars.isEmpty()) executionCache.put(code, bars);
        }
        if (bars != null) {
            for (var b : bars) {
                if (b.date().equals(date)) {
                    return b.volume() > 0 ? OptionalDouble.of(b.open().doubleValue())
                        : OptionalDouble.empty();
                }
            }
        }
        return OptionalDouble.empty();
    }

    @Override
    public OptionalDouble lastAvailablePrice(String code, Market market, LocalDate date, int maxLookback) {
        for (int i = 1; i <= maxLookback; i++) {
            double p = getCachedClosePrice(code, market, date.minusDays(i));
            if (p > 0) return OptionalDouble.of(p);
        }
        return OptionalDouble.empty();
    }

    // ── 内部 ──────────────────────────────────────────

    /**
     * 缓存窗口前置缓冲（自然日）。逐日回测里缓存窗口 [date-460, date+缓冲] 只在缓冲耗尽时
     * 重取一次；旧值 10 天 → 2024 起点的长窗回测每 10 天就要对全市场重取一遍（实测每调仓日
     * 30~40s），buff 提到 120 天后重取次数降约 12 倍。
     */
    private static final int CACHE_AHEAD_DAYS = 120;

    private double getCachedClosePrice(String code, Market market, LocalDate date) {
        var bars = executionCache.get(code);
        int lookback = 460;
        if (bars == null) {
            bars = rawQuery(code, market, date.minusDays(lookback),
                date.plusDays(CACHE_AHEAD_DAYS)); // 执行/NAV 用 raw，QFQ 只用于信号
            if (bars == null) return 0;
            executionCache.put(code, bars);
        } else if (bars.isEmpty() && emptyCacheRetried.add(code)) {
            // 首轮空结果可能来自瞬时缺口；重试一次，失败后保持负缓存避免逐日打库。
            var retried = rawQuery(code, market, date.minusDays(lookback),
                date.plusDays(CACHE_AHEAD_DAYS));
            if (retried != null && !retried.isEmpty()) {
                bars = retried;
                executionCache.put(code, bars);
            }
        }
        KLineBar first = bars.isEmpty() ? null : bars.get(0);
        KLineBar last = bars.isEmpty() ? null : bars.get(bars.size() - 1);
        if (first != null && date.isBefore(first.date())) {
            bars = rawQuery(code, market, date.minusDays(lookback),
                date.plusDays(CACHE_AHEAD_DAYS)); // 执行/NAV 用 raw
            if (bars != null && !bars.isEmpty()) executionCache.put(code, bars);
        } else if (last != null && date.isAfter(last.date())) {
            bars = rawQuery(code, market, date.minusDays(lookback),
                date.plusDays(CACHE_AHEAD_DAYS)); // 执行/NAV 用 raw
            if (bars != null && !bars.isEmpty()) executionCache.put(code, bars);
        }
        if (bars == null) return 0;
        for (var b : bars) {
            if (b.date().equals(date)) return b.close().doubleValue();
        }
        // 非交易日向前回溯找最近收盘价
        for (int i = 1; i <= 10; i++) {
            LocalDate prev = date.minusDays(i);
            for (var b : bars) {
                if (b.date().equals(prev)) return b.close().doubleValue();
            }
        }
        return 0;
    }

    /** 测试/观测：本次运行基准窗口的 SQL 次数与返回行数。 */
    int benchmarkWindowQueries() { return benchmarkWindowQueries.get(); }
    int benchmarkWindowRows() { return benchmarkWindowRows.get(); }
    /** 测试/观测：快照缓存保留的日期数。 */
    int snapshotCacheSize() { return snapshotCache.size(); }

    private double benchmarkChange(LocalDate date, Market market) {
        double today = benchmarkClose(benchmarkCode, date).orElse(0);
        double yesterday = benchmarkClose(benchmarkCode, date.minusDays(1)).orElse(0);
        return (today > 0 && yesterday > 0) ? (today - yesterday) / yesterday : 0;
    }

    @Override
    public OptionalDouble benchmarkClose(String prefixedCode, LocalDate date) {
        String code = IndexCode.normalize(prefixedCode);
        var bars = benchmarkWindow(code, date);
        if (bars.isEmpty()) return OptionalDouble.empty();
        for (var b : bars) {
            if (b.date().equals(date)) return OptionalDouble.of(b.close().doubleValue());
        }
        // 非交易日向前回溯找最近收盘价
        for (int i = 1; i <= 10; i++) {
            LocalDate prev = date.minusDays(i);
            for (var b : bars) {
                if (b.date().equals(prev)) return OptionalDouble.of(b.close().doubleValue());
            }
        }
        return OptionalDouble.empty();
    }

    /**
     * 一次取回该指数 400 日窗口；同日/前一日查询复用同一份，避免 snapshot
     * 的基准收益、择时、月度趋势和管道绩效基准反复读宽区间（B6）。
     */
    private List<KLineBar> benchmarkWindow(String code, LocalDate date) {
        var cached = benchmarkWindows.get(code);
        if (cached != null && cached.bars() != null && !cached.bars().isEmpty()
                && !date.isAfter(cached.anchor())
                && date.isAfter(cached.anchor().minusDays(400))) {
            return cached.bars();
        }
        benchmarkWindowQueries.incrementAndGet();
        var bars = indexStore.query(code, date.minusDays(400), date.plusDays(10));
        benchmarkWindowRows.addAndGet(bars.size());
        if (!bars.isEmpty()) benchmarkWindows.put(code, new BenchmarkWindow(date, bars));
        return bars;
    }

    @Override
    public boolean isKnifeFalling(String code, Market market, LocalDate date) {
        var bars = barsThrough(code, market, date);
        if (bars == null || bars.size() < 70) return false; // 数据不足不拦
        int idx = -1;
        for (int i = bars.size() - 1; i >= 0; i--) {
            if (!bars.get(i).date().isAfter(date)) { idx = i; break; }
        }
        if (idx < 60) return false;
        double close = bars.get(idx).close().doubleValue();
        double close10 = bars.get(idx - 10).close().doubleValue();
        boolean falling = close < close10;
        if (!falling) return false;
        double vol5 = 0, vol60 = 0;
        for (int i = idx - 4; i <= idx; i++) vol5 += bars.get(i).volume();
        vol5 /= 5;
        for (int i = idx - 59; i <= idx; i++) vol60 += bars.get(i).volume();
        vol60 /= 60;
        // 价跌 且 量未缩(5日均量不低于60日均量) → 仍在放量下跌, 飞刀
        return vol5 >= vol60;
    }

    @Override
    public boolean isTrapDay(String code, Market market, LocalDate date) {
        var bars = barsThrough(code, market, date);
        return DistributionDayDetector.isDistributionDay(bars);
    }

    /**
     * 截取 date 当日为止的日K(带缓存), 供量价判定。
     *
     * <p>KLineCacheManager 的缓存窗口是为价格查询建的（含 date 之后最多 10 天），
     * 而 {@link DistributionDayDetector#isDistributionDay} 按"最后一根 = 决策日"判定 —
     * 复用缓存时必须截断到 date，否则回测出场决策被未来 K 线污染。
     */
    private List<KLineBar> barsThrough(String code, Market market, LocalDate date) {
        // 缓存键含 asOf 锚（code@market@date）：顺序/反序查询不同锚不混用；
        // 同时兼容既有按 code 直接 put 的 legacy 缓存（仅作补充命中）。
        String cacheKey = code + "@" + market + "@" + date;
        var cached = KLineCacheManager.get(cacheKey);
        if (cached == null) cached = KLineCacheManager.get(code);
        if (cached != null && !cached.isEmpty()
                && !cached.get(cached.size() - 1).date().isBefore(date)) {
            return truncateToDate(cached, date);
        }
        var bars = safeQuery(code, market, date.minusDays(460), date, date);
        if (bars != null && !bars.isEmpty()) KLineCacheManager.put(cacheKey, bars);
        return bars;
    }

    /**
     * 执行/NAV 的原始价 — 不能用前复权绝对价模拟历史成交：
     * 拆股后 QFQ 价只有 raw 的一半，会让历史现金/手数凭空可买。
     */
    private List<KLineBar> rawQuery(String code, Market market, LocalDate from, LocalDate to) {
        return klineStore.query(code, market, KLineStore.Period.DAILY, from, to,
            KLineStore.ADJUST_NONE);
    }

    /** 量价判定用的 PIT QFQ 查询（严格：因子覆盖不足/存量口径错误由调用方处理）。 */
    /** PIT 严格：因子覆盖不足/存量口径错误直接上抛，不再静默返回空列表。 */
    private List<KLineBar> safeQuery(String code, Market market, LocalDate from, LocalDate to,
                                     LocalDate asOf) {
        return klineStore.query(code, market, KLineStore.Period.DAILY, from, to,
            KLineStore.ADJUST_QFQ, asOf);
    }

    /** 丢弃 date 之后的 bar（缓存列表按日期升序，后缀即全部未来行）。 */
    private static List<KLineBar> truncateToDate(List<KLineBar> bars, LocalDate date) {
        int end = bars.size();
        while (end > 0 && bars.get(end - 1).date().isAfter(date)) end--;
        return end == bars.size() ? bars : bars.subList(0, end);
    }

    /** 加载板块热度映射（实例级缓存，每次 snapshot 调用时刷新）。 */
    private Map<String, Double> loadSectorHeat(LocalDate date) {
        try {
            var heatMap = sectorHeatService.getHeatMapAsOf(date);
            @SuppressWarnings("unchecked")
            var sectors = (List<Map<String, Object>>) heatMap.get("sectors");
            if (sectors != null) {
                var result = new HashMap<String, Double>();
                for (var s : sectors) {
                    result.put((String) s.get("name"),
                        ((Number) s.getOrDefault("changePct", 0.0)).doubleValue());
                }
                return result;
            }
        } catch (Exception e) { /* 忽略，返回空 */ }
        return Map.of();
    }

    /** 计算基准指数的择时分 (0-100) — 惰性加载，使用进程级共享缓存。 */
    private double computeTimingScore(LocalDate date, Market market) {
        var bars = loadBenchmarkBars(date, market);
        return TimingScoreUtil.score(bars);
    }

    /** 计算基准指数 60 日回撤深度。 */
    private double computeBenchmarkDrawdown(LocalDate date, Market market) {
        var bars = loadBenchmarkBars(date, market);
        if (bars.isEmpty()) return 0;
        int n = bars.size();
        double today = bars.get(n - 1).close().doubleValue();
        double max60 = today;
        for (int i = Math.max(0, n - 60); i < n; i++) {
            double v = bars.get(i).close().doubleValue();
            if (v > max60) max60 = v;
        }
        return max60 > 0 ? (max60 - today) / max60 : 0;
    }

    /** 趋势研判: 200MA方向 + 价格位置 → 2=BULL 1=CHOP 0=BEAR */
    private int computeTrendRegime(LocalDate date, Market market) {
        var bars = loadBenchmarkBars(date, market);
        if (bars.isEmpty() || bars.size() < 200) return 1;
        var regime = com.jujin.harness.strategy.TimingScoreUtil.regime(bars);
        return switch (regime) {
            case BULL -> 2;
            case BEAR -> 0;
            default  -> 1;
        };
    }

    /**
     * 200MA 拐头判定 — MA200(今日) 对比 MA200(5 交易日前)。
     * 复用 loadBenchmarkBars 的实例级缓存（同日 snapshot 计算一次）。
     * 数据不足(<205 根)返回 false — 宁可错杀也不给假牛放行。
     */
    @Override
    public boolean benchmarkMa200Rising(LocalDate date) {
        var bars = loadBenchmarkBars(date, Market.CN);
        int n = bars.size();
        if (n < 205) return false;
        double maNow = 0, maPrev = 0;
        for (int i = n - 200; i < n; i++) maNow += bars.get(i).close().doubleValue();
        maNow /= 200;
        for (int i = n - 205; i < n - 5; i++) maPrev += bars.get(i).close().doubleValue();
        maPrev /= 200;
        return maNow > maPrev;
    }

    /**
     * 月K大趋势研判 — 底部区域三态状态机 (VALUE 逆向建仓的宏观闸门):
     * <ul>
     *   <li>{@link MarketSnapshot#PHASE_WAIT} 0: 月K收盘 &lt; 5月均线 且 5月均线下行 → 只观察等拐头</li>
     *   <li>{@link MarketSnapshot#PHASE_PROBE} 1: 5月均线走平/拐头向上 → 底仓试探区</li>
     *   <li>{@link MarketSnapshot#PHASE_FULL} 2: 月K站上5月均线 且 均线向上 → 正常建仓/补仓</li>
     * </ul>
     * 需至少 12 根月K(一年), 数据不足返回 FULL(不限制)。
     */
    private int computeMonthlyPhase(LocalDate date, Market market) {
        var bars = loadBenchmarkBars(date, market);
        if (bars.size() < 12 * 21) return MarketSnapshot.PHASE_FULL;
        // 聚合为月K收盘序列 (一行一月, 只取每月最后一个收盘)
        var closes = new ArrayList<Double>();
        java.time.YearMonth cur = null;
        double close = 0;
        for (var b : bars) {
            var ym = java.time.YearMonth.from(b.date());
            if (cur != null && !ym.equals(cur)) closes.add(close);
            close = b.close().doubleValue();
            cur = ym;
        }
        if (cur != null) closes.add(close);
        int n = closes.size();
        if (n < 12) return MarketSnapshot.PHASE_FULL;
        double ma5 = 0, ma5Prev = 0;
        for (int i = n - 5; i < n; i++) ma5 += closes.get(i);
        ma5 /= 5;
        for (int i = n - 6; i < n - 1; i++) ma5Prev += closes.get(i);
        ma5Prev /= 5;
        double latest = closes.get(n - 1);
        if (latest >= ma5 && ma5 >= ma5Prev) return MarketSnapshot.PHASE_FULL;
        if (latest < ma5 && ma5 < ma5Prev) return MarketSnapshot.PHASE_WAIT;
        return MarketSnapshot.PHASE_PROBE;
    }

    /** 截取基准 K 线到指定日期（实例级缓存，按日期重新加载）— 独立指数命名空间。 */
    private List<KLineBar> loadBenchmarkBars(LocalDate date, Market market) {
        var benchmarkBars = benchmarkWindow(benchmarkCode, date);
        if (benchmarkBars == null || benchmarkBars.isEmpty()) return List.of();
        var slice = new ArrayList<KLineBar>();
        for (var b : benchmarkBars) {
            if (!b.date().isAfter(date)) slice.add(b);
        }
        return slice;
    }
}
