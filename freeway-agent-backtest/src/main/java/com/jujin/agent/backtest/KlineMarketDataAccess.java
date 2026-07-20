package com.jujin.agent.backtest;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.strategy.TimingScoreUtil;
import com.jujin.agent.strategy.SectorHeatService;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.*;

/**
 * 默认市场数据实现 — 基于 KlineStore + SectorHeatService + TradingCalendar。
 *
 * <p>每次 snapshot() 调用会读取 K 线文件获取当日收盘价，结果缓存在
 * 回测生命周期内以避免重复读取。
 */
public final class KlineMarketDataAccess implements MarketDataAccess {

    private final KlineStore klineStore;
    private final StockInfoIndex stockInfoIndex;
    private final SectorHeatService sectorHeatService;

    // 回测生命周期缓存: date → snapshot (实例级，轻量)
    private final Map<LocalDate, MarketSnapshot> snapshotCache = new HashMap<>();

    /** 基准指数的 K 线缓存（实例级，随 snapshot 日期刷新）。 */
    private List<KLineBar> benchmarkBars;
    private LocalDate benchmarkBarsDate;
    private final String benchmarkCode;

    @Inject
    public KlineMarketDataAccess(KlineStore klineStore, StockInfoIndex stockInfoIndex,
                                  SectorHeatService sectorHeatService) {
        this(klineStore, stockInfoIndex, sectorHeatService, "000905");
    }

    public KlineMarketDataAccess(KlineStore klineStore, StockInfoIndex stockInfoIndex,
                                  SectorHeatService sectorHeatService, String benchmarkCode) {
        this.klineStore = klineStore;
        this.stockInfoIndex = stockInfoIndex;
        this.sectorHeatService = sectorHeatService;
        this.benchmarkCode = benchmarkCode;
    }

    @Override
    public MarketSnapshot snapshot(LocalDate date, Market market) {
        var cached = snapshotCache.get(date);
        if (cached != null) return cached;

        // 预加载候选池股票价格（策略通常从TopN中选股，1000只覆盖合理宽度）
        double benchChange = benchmarkChange(date, market);
        var prices = new HashMap<String, Double>();
        var suspensions = new HashMap<String, Boolean>();
        var topCodes = stockInfoIndex.allCnCodes().stream().limit(1000).toList();
        for (String code : topCodes) {
            double price = getCachedClosePrice(code, market, date);
            if (price > 0) {
                prices.put(code, price);
                suspensions.put(code, false);
            } else {
                suspensions.put(code, true);
            }
        }

        // 择时分 + 60日回撤: 对基准指数做技术分析
        double timingScore = computeTimingScore(date, market);
        double drawdown60d = computeBenchmarkDrawdown(date, market);

        // 板块热度: 加载当前最新的板块涨跌数据
        Map<String, Double> sectorHeat = loadSectorHeat(date);

        // 趋势研判: 基于200日均线的大周期方向 (MOMENTUM择时空仓用)
        int regime = computeTrendRegime(date, market);
        var snapshot = new MarketSnapshot(date, market, prices,
            sectorHeat, suspensions, benchChange, 0.0, timingScore, drawdown60d, regime, this,
            sectorHeatService::getConceptTags);
        snapshotCache.put(date, snapshot);
        return snapshot;
    }

    @Override
    public OptionalDouble closingPrice(String code, Market market, LocalDate date) {
        double p = getCachedClosePrice(code, market, date);
        return p > 0 ? OptionalDouble.of(p) : OptionalDouble.empty();
    }

    @Override
    public OptionalDouble openPrice(String code, Market market, LocalDate date) {
        // 先查缓存, 确保缓存覆盖目标日期(类似 getCachedClosePrice 的越界重载)
        var bars = KLineCacheManager.get(code);
        if (bars == null || bars.isEmpty() || date.isBefore(bars.get(0).date())
            || date.isAfter(bars.get(bars.size() - 1).date())) {
            bars = klineStore.query(code, market, KlineStore.Period.DAILY,
                date.minusDays(100), date.plusDays(10));
            if (bars != null && !bars.isEmpty()) KLineCacheManager.put(code, bars);
        }
        if (bars != null) {
            for (var b : bars) {
                if (b.date().equals(date)) return OptionalDouble.of(b.open().doubleValue());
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

    private double getCachedClosePrice(String code, Market market, LocalDate date) {
        var bars = KLineCacheManager.get(code);
        // 基准指数预加载全量(10年), 避免增量加载的边界问题
        int lookback = code.equals(benchmarkCode) ? 3650 : 500;
        if (bars == null) {
            bars = klineStore.query(code, market, KlineStore.Period.DAILY,
                date.minusDays(lookback), date.plusDays(10));
            if (bars == null) return 0;
            KLineCacheManager.put(code, bars);
        }
        KLineBar first = bars.isEmpty() ? null : bars.get(0);
        KLineBar last = bars.isEmpty() ? null : bars.get(bars.size() - 1);
        if (first != null && date.isBefore(first.date())) {
            bars = klineStore.query(code, market, KlineStore.Period.DAILY,
                date.minusDays(lookback), date.plusDays(10));
            if (bars != null && !bars.isEmpty()) KLineCacheManager.put(code, bars);
        } else if (last != null && date.isAfter(last.date())) {
            bars = klineStore.query(code, market, KlineStore.Period.DAILY,
                date.minusDays(lookback), date.plusDays(10));
            if (bars != null && !bars.isEmpty()) KLineCacheManager.put(code, bars);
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

    private double benchmarkChange(LocalDate date, Market market) {
        double today = getCachedClosePrice("000905", market, date);
        double yesterday = getCachedClosePrice("000905", market, date.minusDays(1));
        return (today > 0 && yesterday > 0) ? (today - yesterday) / yesterday : 0;
    }

    /** 加载板块热度映射（实例级缓存，每次 snapshot 调用时刷新）。 */
    private Map<String, Double> loadSectorHeat(LocalDate date) {
        try {
            var heatMap = sectorHeatService.getHeatMap();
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
        var regime = com.jujin.agent.strategy.TimingScoreUtil.regime(bars);
        return switch (regime) {
            case BULL -> 2;
            case BEAR -> 0;
            default  -> 1;
        };
    }

    /** 截取基准 K 线到指定日期（实例级缓存，按日期重新加载）。 */
    private List<KLineBar> loadBenchmarkBars(LocalDate date, Market market) {
        if (benchmarkBars == null || !date.equals(benchmarkBarsDate)) {
            benchmarkBars = klineStore.query("000905", market, KlineStore.Period.DAILY,
                date.minusDays(400), date.plusDays(10));
            benchmarkBarsDate = date;
        }
        if (benchmarkBars == null || benchmarkBars.isEmpty()) return List.of();
        var slice = new ArrayList<KLineBar>();
        for (var b : benchmarkBars) {
            if (!b.date().isAfter(date)) slice.add(b);
        }
        return slice;
    }
}
