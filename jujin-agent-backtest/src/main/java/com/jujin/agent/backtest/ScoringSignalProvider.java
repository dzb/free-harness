package com.jujin.agent.backtest;

import com.jujin.agent.strategy.StockScore;
import com.jujin.agent.strategy.FactorEngine;
import com.jujin.agent.strategy.StockFactors;
import com.jujin.agent.strategy.Factor;
import com.jujin.agent.strategy.SectorHeatService;
import com.jujin.agent.strategy.StrategyDef;
import com.jujin.agent.strategy.BatchFactorPipeline;
import com.jujin.agent.strategy.GateService;
import com.jujin.agent.strategy.CounterStrikeDetector;
import com.jujin.agent.strategy.VolumeProfileEngine;
import com.jujin.agent.strategy.VolumePriceClassifier;
import com.jujin.agent.strategy.StrategyWeights;
import com.jujin.agent.backtest.trade.Order;
import com.jujin.agent.backtest.trade.TradingStrategy;
import com.jujin.agent.backtest.trade.AdjustType;
import com.jujin.agent.backtest.trade.ExitReason;
import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.TradingCalendar;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.UniverseFilter;
import com.jujin.agent.data.db.KlineStore;

import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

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
    private final KlineStore klineStore;
    private final FinDataStore finDataStore;
    private final SectorHeatService sectorHeatService;

    /** 批量因子管道 — 非空时启用批量 I/O 模式替代逐股票循环。 */
    private final BatchFactorPipeline batchPipeline;

    /** 评分刷新间隔（交易日），可配置。动量 10天/价值 20天/GARP 10天 */
    private int scoreRefreshInterval = 5;

    /** 基本面出版延迟（天），取自 StrategyParams.FactorParams.publishLagDays。 */
    private final int publishLagDays;

    /** 逆击回补开关 — 减半观察仓出现多头逆击信号时买回减掉仓位。 */
    private boolean counterStrikeBuyBack = true;

    /** 周K趋势确认开关 — 减半观察仓周K跌破5周均线时清剩余, 逆击回补需周K收复。 */
    private boolean weeklyTrendConfirm = true;

    private static final CounterStrikeDetector COUNTER_STRIKE = new CounterStrikeDetector();
    /** 日线回撤预警阈值 — 与双确认/减半阈值一致(20%)。 */
    private static final double TRAILING_DRAWDOWN = 0.20;

    /** 持仓股每日实时评分开关 — 关闭后双确认使用每周全市场缓存分。 */
    private boolean heldDailyScoring = true;

    /** 权重校准覆盖 — 非空时用 override.composite() 排序而非 def.score()。 */
    private StrategyDef.Override rankingOverride;

    /** 评分缓存 — 避免每个交易日都重新评分全量 5000+ 股票 */
    private LocalDate scoreCacheDate;
    private List<StockScore> scoreCache;

    /** 持久化分数缓存目录 — 按(策略,日期)分片, JSONL格式 */
    private static final Path SCORE_CACHE_DIR = Path.of(
        System.getProperty("user.home"), ".freeway-agent", "outputs", "score-cache");

    public ScoringSignalProvider(TradingStrategy strategy, StockInfoIndex stockInfoIndex,
                                  FactorEngine factorEngine,
                                  KlineStore klineStore,
                                  FinDataStore finDataStore,
                                  SectorHeatService sectorHeatService) {
        this(strategy, stockInfoIndex, factorEngine, klineStore, finDataStore, sectorHeatService, null);
    }

    /** 全参构造，含批量管道。 */
    public ScoringSignalProvider(TradingStrategy strategy, StockInfoIndex stockInfoIndex,
                                  FactorEngine factorEngine,
                                  KlineStore klineStore,
                                  FinDataStore finDataStore,
                                  SectorHeatService sectorHeatService,
                                  BatchFactorPipeline batchPipeline) {
        this.strategy = strategy;
        this.stockInfoIndex = stockInfoIndex;
        this.factorEngine = factorEngine;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.sectorHeatService = sectorHeatService;
        this.batchPipeline = batchPipeline;
        // 从策略参数中自动读取评分刷新间隔
        var sid = strategy.definition().id();
        this.scoreRefreshInterval = StrategyParams.defaultsFor(sid).factor().scoreRefreshInterval();
        this.publishLagDays = StrategyParams.defaultsFor(sid).factor().publishLagDays();
        // 校准闭环：存在已保存的校准权重时自动生效（composite 排序）
        StrategyWeights.load(sid).ifPresent(cal ->
            this.rankingOverride = new StrategyDef.Override(strategy.definition(), cal.weights()));
    }

    public ScoringSignalProvider withRefreshInterval(int days) {
        this.scoreRefreshInterval = days;
        return this;
    }

    /** 开关逆击回补(默认开启)。 */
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

    /** 设置权重校准覆盖 — 使排序使用被覆写的 composite 分。 */
    public ScoringSignalProvider withRankingOverride(StrategyDef.Override override) {
        this.rankingOverride = override;
        return this;
    }

    /** 创建新实例同时继承数据依赖 — 供回测引擎多日期复用。 */
    public ScoringSignalProvider freshCopy() {
        var copy = new ScoringSignalProvider(strategy, stockInfoIndex,
            factorEngine, klineStore, finDataStore, sectorHeatService, batchPipeline);
        if (rankingOverride != null) copy.rankingOverride = this.rankingOverride;
        return copy;
    }

    /** 返回关联的策略定义。 */
    public StrategyDef definition() { return strategy.definition(); }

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
        if (heldDailyScoring && scoreCacheDate != null && !holdings.isEmpty()) {
            ranked = refreshHeldScores(ranked, holdings, date);
        }

        var orders = strategy.evaluate(date, snapshot, holdings, availableCash, ranked);
        if (counterStrikeBuyBack && !holdings.isEmpty()) {
            orders = concat(orders, detectCounterStrikeBuyBacks(holdings, date, orders));
        }
        if (weeklyTrendConfirm && !holdings.isEmpty()) {
            orders = concat(orders, detectWeeklyTrendBreak(orders, holdings, snapshot, date));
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
                var bars = klineStore.query(pos.code(), Market.CN,
                    asOf.minusDays(150), asOf);
                if (bars.size() < 60) continue;
                var result = COUNTER_STRIKE.detect(bars);
                if (result.hasActiveSignal()
                        && result.latestSignal().type() != CounterStrikeDetector.StrikeType.BEARISH
                        && weeklyTrendRestored(weeklyBars(pos.code(), asOf))) {
                    orders.add(new Order.Adjust(pos.code(), AdjustType.BUY_BACK, 0,
                        String.format("逆击回补 %s", result.latestSignal().description())));
                }
            } catch (Exception ignored) { /* 单股检测失败不阻塞 */ }
        }
        return orders;
    }

    /**
     * 周K趋势确认清仓 — 减半观察仓日线回撤≥15%且周K收盘跌破5周均线(周线趋势破坏)时清剩余。
     * 波动大=股性活, 日线回撤只减半, 只有周线级别破坏才认定趋势结束。
     */
    private List<Order> detectWeeklyTrendBreak(List<Order> existing, List<Position> holdings,
                                                MarketSnapshot snapshot, LocalDate asOf) {
        var orders = new ArrayList<Order>();
        for (var pos : holdings) {
            if (pos.trailingReducedShares() <= 0) continue; // 仅减半观察仓
            if (hasExitFor(existing, pos.code())) continue;
            try {
                double price = snapshot.price(pos.code());
                if (price <= 0 || pos.peakPrice() <= 0) continue;
                double dd = price / pos.peakPrice() - 1;
                if (dd > -TRAILING_DRAWDOWN) continue; // 日线回撤未到预警
                var weekly = weeklyBars(pos.code(), asOf);
                if (weeklyTrendBroken(weekly)) {
                    double ma5 = weeklyMa5(weekly);
                    orders.add(new Order.Exit(pos.code(), ExitReason.TAKE_PROFIT,
                        String.format("周K破位 收%.2f<MA5%.2f",
                            weekly.get(weekly.size() - 1).close().doubleValue(),
                            ma5)));
                }
            } catch (Exception ignored) { /* 单股检测失败不阻塞 */ }
        }
        return orders;
    }

    private List<KLineBar> weeklyBars(String code, LocalDate asOf) {
        return klineStore.query(code, Market.CN, KlineStore.Period.WEEKLY,
            asOf.minusDays(250), asOf);
    }

    /** 周K趋势破坏: 最新周收盘 < 5周均线(需至少6根周K)。 */
    static boolean weeklyTrendBroken(List<KLineBar> weekly) {
        if (weekly == null || weekly.size() < 6) return false;
        return weekly.get(weekly.size() - 1).close().doubleValue() < weeklyMa5(weekly);
    }

    /** 周K趋势恢复: 最新周收盘 > 5周均线(需至少6根周K)。 */
    static boolean weeklyTrendRestored(List<KLineBar> weekly) {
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
        var def = strategy.definition();
        var out = new ArrayList<>(ranked);
        for (var pos : holdings) {
            try {
                var identity = stockInfoIndex.getIdentity(pos.code());
                if (identity == null) continue;
                var factors = factorEngine.compute(identity, asOf);
                if (factors.available() < 3) continue;
                if (def == StrategyDef.VALUE || def == StrategyDef.GARP) {
                    addValueFactors(factors, identity, asOf);
                }
                var ss = StockScore.fromFactors(pos.code(), identity.name(), industryOf(identity), factors);
                for (int i = 0; i < out.size(); i++) {
                    if (out.get(i).code().equals(pos.code())) {
                        out.set(i, ss);
                        break;
                    }
                }
            } catch (Exception ignored) { /* 单股评分失败不阻塞 */ }
        }
        return out;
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
        // 1. 批量管道快速路径（如果可用）
        if (batchPipeline != null) {
            var scored = batchPipeline.computeAsOf(asOf, strategy.definition(), publishLagDays);
            if (scored.size() > 100) { // 至少 100 个有效结果才信任
                LOG.info("BatchFactor: {} stocks scored via batch pipeline", scored.size());
                var result = scored.stream().map(Map.Entry::getKey).toList();
                // 持久化到磁盘缓存
                var def = strategy.definition();
                Path cacheFile = SCORE_CACHE_DIR.resolve(def.id() + "_" + asOf + ".jsonl");
                saveScoreCache(cacheFile, result);
                return result;
            }
            LOG.debug("BatchFactor: only {} results, falling back to sequential", scored.size());
        }

        // 2. 持久化缓存: 按(strategy, date)分片, 旧日期永久有效
        var def = strategy.definition();
        Path cacheFile = SCORE_CACHE_DIR.resolve(def.id() + "_" + asOf + ".jsonl");
        if (Files.exists(cacheFile)) {
            var cached = loadScoreCache(cacheFile);
            if (!cached.isEmpty()) {
                LOG.debug("Score cache hit: {} stocks for {}@{}", cached.size(), def.id(), asOf);
                if (LOG.isInfoEnabled() && !cached.isEmpty()) {
                    String top = cached.subList(0, Math.min(10, cached.size())).stream()
                        .map(s -> String.format("%s(%s)=%.1f", s.code(), s.name(),
                            s.compositeFor(def.id())))
                        .collect(Collectors.joining(", "));
                    LOG.info("选股@{} 策略[{}] 缓存命中 {}只, Top10: {}", asOf, def.id(), cached.size(), top);
                }
                return cached;
            }
        }

        // 2. 缓存不存在 — 从 FactorEngine 实时计算
        var codes = stockInfoIndex.allCnCodes();
        var scored = new ArrayList<Map.Entry<StockScore, Double>>();

        // 单轮评分缓存: 避免门禁+FactorEngine重复查询同一份H2基本面
        var fundCache = new HashMap<String, List<String>>();

        int total = 0, noId = 0, st = 0, illiquid = 0, gateFail = 0, factorFail = 0;

        for (String code : codes) {
            try {
                total++;
                var identity = stockInfoIndex.getIdentity(code);
                if (identity == null) { noId++; continue; }
                if (UniverseFilter.isStStock(identity.name())) { st++; continue; }
                if (!UniverseFilter.isLiquid(code, asOf, klineStore)) { illiquid++; continue; }

                // 预取基本面(全策略共用,门禁+因子计算各取所需)
                List<String> fundLines = fundCache.computeIfAbsent(code,
                    k -> finDataStore.queryHistory(k, asOf, publishLagDays, 16));

                // 价值型门禁
                if (def == StrategyDef.VALUE) {
                    if (!GateService.valueQualityPass(fundLines)) { gateFail++; continue; }
                    if (!GateService.valueScalePass(fundLines)) { gateFail++; continue; }
                }
                if (def == StrategyDef.MOMENTUM && !GateService.momentumQualityPass(fundLines)) { gateFail++; continue; }

                StockFactors factors = factorEngine.compute(identity, asOf, fundLines);

                // 质量闸门
                if (factors.available() < 3) { factorFail++; continue; }

                // 策略专有因子: VALUE/GARP 跑逆击+供应消耗, Momentum 不需要
                if (def == StrategyDef.VALUE || def == StrategyDef.GARP) {
                    addValueFactors(factors, identity, asOf);
                }

                double custom = def.score(factors);

                var ss = StockScore.fromFactors(code, identity.name(), industryOf(identity), factors);

                // 校准模式：用 override 的 composite 分排序（无覆盖时用因子综合分）
                double rankScore = rankingOverride != null
                    ? rankingOverride.composite(ss.techScore(), ss.fundamentalScore(),
                        ss.sentimentScore(), ss.flowScore())
                    : custom;
                scored.add(new AbstractMap.SimpleEntry<>(ss, rankScore));
            } catch (Exception e) { /* skip */ }
        }

        // 跨行业标准化: 同行业内的PE/PB才有可比性
        if (def == StrategyDef.VALUE) {
            applyIndustryNormalization(scored);
        }
        scored.sort(Map.Entry.<StockScore, Double>comparingByValue().reversed());

        LOG.info("ScoreFilter: total={} noId={} st={} illiquid={} gateFail={} factorFail={} scored={}",
            total, noId, st, illiquid, gateFail, factorFail, scored.size());

        if (LOG.isInfoEnabled() && !scored.isEmpty()) {
            String top = scored.stream().limit(10)
                .map(en -> String.format("%s(%s)=%.1f", en.getKey().code(),
                    en.getKey().name(), en.getValue()))
                .collect(Collectors.joining(", "));
            LOG.info("选股@{} 策略[{}] 全市场{}只评分完成, Top10(综合分): {}",
                asOf, def.id(), scored.size(), top);
        }

        var result = scored.stream().map(Map.Entry::getKey).toList();

        // 3. 写入持久化缓存 — 旧日期永不变化, 后续回测直接复用
        saveScoreCache(cacheFile, result);

        return result;
    }

    // ═══════════════════════════════════════════════════════════════
    // 分数缓存 I/O
    // ═══════════════════════════════════════════════════════════════

    private static List<StockScore> loadScoreCache(Path file) {
        try {
            var scores = new ArrayList<StockScore>();
            for (String line : Files.readAllLines(file)) {
                if (line.isBlank()) continue;
                var o = JsonUtils.parseObject(line);
                if (o == null) continue;
                scores.add(new StockScore(
                    o.getString("code"), o.getString("name"), o.getString("industry"),
                    dbl(o, "techScore"), dbl(o, "fundamentalScore"),
                    dbl(o, "sentimentScore"), dbl(o, "flowScore"),
                    dbl(o, "valueScore"), dbl(o, "momentumScore"), dbl(o, "garpScore"),
                    dbl(o, "valuationScore"), dbl(o, "roadmapStage")));
            }
            return scores;
        } catch (IOException e) {
            LOG.warn("Failed to load score cache {}: {}", file, e.getMessage());
            return List.of();
        }
    }

    private static void saveScoreCache(Path file, List<StockScore> scores) {
        try {
            Files.createDirectories(file.getParent());
            var sb = new StringBuilder();
            for (var s : scores) {
                sb.append(JsonUtils.stringify(s.toJson())).append('\n');
            }
            Files.writeString(file, sb.toString());
        } catch (IOException e) {
            LOG.warn("Failed to save score cache {}: {}", file, e.getMessage());
        }
    }

    private static double dbl(com.jujin.freeway.commons.json.JsonObject o, String k) {
        Object v = o.get(k);
        if (v == null) return 0;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return 0; }
    }

    /** 价值型: 行业内PE/PB标准化 — 银行5x和芯片50x不可直接比较。 */
    private void applyIndustryNormalization(ArrayList<Map.Entry<StockScore, Double>> scored) {
        // 按概念标签分组, 计算每组中位数
        Map<String, List<Double>> tagScores = new HashMap<>();
        for (var e : scored) {
            var tags = sectorHeatService.getConceptTags(e.getKey().code());
            if (tags.isEmpty()) continue;
            String primary = tags.get(0); // 第一个概念标签作为主行业
            tagScores.computeIfAbsent(primary, k -> new ArrayList<>()).add(e.getValue());
        }
        // 组内标准化: 偏离中位数超过15%的部分打折
        for (var e : scored) {
            var tags = sectorHeatService.getConceptTags(e.getKey().code());
            if (tags.isEmpty()) continue;
            var values = tagScores.get(tags.get(0));
            if (values == null || values.size() < 5) continue;
            values.sort(Double::compareTo);
            double median = values.get(values.size() / 2);
            if (median <= 0) continue;
            double deviation = (e.getValue() - median) / median;
            if (deviation > 0.15) {
                // 偏离行业中位数15%以上的高估值 → 打折
                e.setValue(e.getValue() * (1 - (deviation - 0.15) * 0.5));
            }
        }
    }

    private String industryOf(StockIdentity id) {
        try { return stockInfoIndex.getCore(id).industry(); }
        catch (Exception e) { return ""; }
    }

    // ═══════════════════════════════════════════════════════════════
    // 策略专有因子: VALUE (逆击+供应消耗)
    // ═══════════════════════════════════════════════════════════════

    /** 为 VALUE 策略补充逆击+供应消耗因子(这些因子只对价值反转有意义)。 */
    private void addValueFactors(StockFactors factors, StockIdentity stock, LocalDate asOf) {
        try {
            var bars = klineStore.query(stock.code(), Market.CN, KlineStore.Period.DAILY,
                asOf.minusDays(400), asOf);
            if (bars == null || bars.size() < 60) return;

            double pricePos52w = VolumePriceClassifier.calcPricePos52w(bars);
            var profile = new VolumeProfileEngine().build(bars);
            var strikes = new CounterStrikeDetector().detect(bars, profile);

            if (strikes.hasActiveSignal()) {
                factors.put(Factor.COUNTER_STRIKE, strikes.latestSignal().confidence());
            }
            if (profile.isValid()) {
                double supply = calcSupplyExhaust(bars, profile, pricePos52w);
                if (supply > 0) factors.put(Factor.SUPPLY_EXHAUST, supply);
            }
        } catch (Exception e) { /* best-effort, skip on failure */ }
    }

    /** 供应消耗强度: 当前价附近有HVN且缩量通过。 */
    private static double calcSupplyExhaust(List<? extends KLineBar> bars,
                                              VolumeProfileEngine.VolumeProfile profile,
                                              double pricePos52w) {
        if (profile == null || !profile.isValid()) return 0;
        double currentPrice = profile.currentPrice();
        if (currentPrice <= 0) return 0;

        double nearestHvnAbove = 0, nearestHvnBelow = 0;
        for (var lvl : profile.levels()) {
            if (!lvl.isHVN()) continue;
            double mid = (lvl.priceBottom() + lvl.priceTop()) / 2;
            if (mid > currentPrice && (nearestHvnAbove == 0 || mid < nearestHvnAbove)) nearestHvnAbove = mid;
            if (mid < currentPrice && mid > nearestHvnBelow) nearestHvnBelow = mid;
        }

        double score = 0;
        if (nearestHvnAbove > 0 && pricePos52w > 0.50) {
            double dist = (nearestHvnAbove - currentPrice) / currentPrice;
            if (dist < 0.03) {
                int n = bars.size();
                double vol5 = 0;
                for (int i = n - 5; i < n; i++) vol5 += bars.get(i).volume();
                double vol20 = 0;
                for (int i = n - 20; i < n; i++) vol20 += bars.get(i).volume();
                double avgVol5 = vol5 / 5;
                double avgVol20 = vol20 / 20;
                double volRatio = avgVol20 > 0 ? avgVol5 / avgVol20 : 1;
                if (volRatio < 0.8) score = Math.max(score, 70 + (1 - volRatio) * 30);
            }
        }
        if (nearestHvnBelow > 0 && pricePos52w < 0.50) {
            double dist = (currentPrice - nearestHvnBelow) / nearestHvnBelow;
            if (Math.abs(dist) < 0.01) score = Math.max(score, 30);
        }
        return Math.max(0, Math.min(100, score));
    }
}
