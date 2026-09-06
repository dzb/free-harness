package com.jujin.harness.strategy.runtime;

import com.jujin.harness.backtest.MarketSnapshot;
import com.jujin.harness.backtest.Position;
import com.jujin.harness.backtest.SignalProvider;
import com.jujin.harness.backtest.trade.AdjustType;
import com.jujin.harness.backtest.trade.ExitReason;
import com.jujin.harness.backtest.trade.Order;
import com.jujin.harness.data.db.FinDataStore;
import com.jujin.harness.data.db.KlineStore;
import com.jujin.harness.data.indicator.CounterStrikeDetector;
import com.jujin.harness.data.KLineBar;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.service.StockInfoIndex;
import com.jujin.harness.data.service.UniverseFilter;
import com.jujin.harness.data.StockIdentity;
import com.jujin.harness.data.TradingCalendar;
import com.jujin.harness.strategy.BatchFactorPipeline;
import com.jujin.harness.strategy.FactorEngine;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.harness.strategy.StockFactors;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.StrategyDef;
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
    private final KlineStore klineStore;
    private final FinDataStore finDataStore;
    private final SectorHeatService sectorHeatService;

    /** 批量因子管道 — 非空时启用批量 I/O 模式替代逐股票循环。 */
    private final BatchFactorPipeline batchPipeline;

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

    private static final Path SCORE_CACHE_DIR = Path.of(
        System.getProperty("user.home"), ".free-harness", "outputs", "score-cache");
    /** 因子/排序逻辑变更时隔离旧缓存，避免回测悄悄继续使用旧权重。 */
    private static final String SCORE_CACHE_VERSION = "v6";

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
            if (!Files.exists(SCORE_CACHE_DIR)) return 0;
            try (var files = Files.list(SCORE_CACHE_DIR)) {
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
        if (heldDailyScoring && scoreCacheDate != null && !holdings.isEmpty()) {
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
                var bars = klineStore.query(pos.code(), Market.CN,
                    asOf.minusDays(150), asOf, KlineStore.ADJUST_QFQ); // V2 显式口径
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
            } catch (Exception ignored) { /* 单股检测失败不阻塞 */ }
        }
        return orders;
    }

    private List<KLineBar> weeklyBars(String code, LocalDate asOf) {
        return klineStore.query(code, Market.CN, KlineStore.Period.WEEKLY,
            asOf.minusDays(250), asOf, KlineStore.ADJUST_QFQ); // V2 显式口径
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
        for (var pos : holdings) {
            try {
                var identity = stockInfoIndex.getIdentity(pos.code());
                if (identity == null) continue;
                var factors = factorEngine.compute(identity, asOf);
                if (factors.available() < 3) continue;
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
        var sid = strategy.strategyId();
        Path cacheFile = SCORE_CACHE_DIR.resolve(
            sid + "_" + SCORE_CACHE_VERSION + "_" + asOf + ".jsonl");

        // 1. 持久化缓存优先: 历史日期评分永不变化, 直接复用避免全市场重算
        if (Files.exists(cacheFile)) {
            var cached = loadScoreCache(cacheFile);
            if (!cached.isEmpty()) {
                LOG.debug("Score cache hit: {} stocks for {}@{}", cached.size(), sid, asOf);
                if (LOG.isInfoEnabled() && !cached.isEmpty()) {
                    String top = cached.subList(0, Math.min(10, cached.size())).stream()
                        .map(s -> String.format("%s(%s)=%.1f", s.code(), s.name(),
                            s.compositeFor(sid)))
                        .collect(Collectors.joining(", "));
                    LOG.info("选股@{} 策略[{}] 缓存命中 {}只, Top10: {}", asOf, sid, cached.size(), top);
                }
                return cached;
            }
        }

        // 因子版本升级但只有宇宙过滤变化时，复用上一版已验证分数，
        // 只对候选做廉价的北交所过滤，避免重新扫描整张 K 线大表。
        for (String legacyPrefix : strategy.legacyScoreCacheFiles()) {
            var legacyFile = SCORE_CACHE_DIR.resolve(legacyPrefix + "_" + asOf + ".jsonl");
            if (!Files.exists(legacyFile)) continue;
            var legacy = loadScoreCache(legacyFile);
            if (legacy.isEmpty()) continue;
            var filtered = strategy.excludeBse()
                ? filterValueUniverse(legacy) : legacy;
            saveScoreCache(cacheFile, filtered);
            if (strategy.excludeBse()) {
                LOG.info("Value BSE filter: {} → {} candidates for {}",
                    legacy.size(), filtered.size(), asOf);
            } else {
                LOG.info("Score cache migrated: {} stocks for {}@{}",
                    filtered.size(), sid, asOf);
            }
            return filtered;
        }

        // 2. 批量管道快速路径（如果可用）
        // 信任门槛: CN 全市场 ~5200 只, 健康批量覆盖 700+; 基本面数据退化时批量只剩
        // 117-164 只(门禁缺数据误杀) — 混入缓存会造成新旧日期评分口径断裂, 必须回退序列路径。
        if (batchPipeline != null) {
            var scored = batchPipeline.computeAsOf(asOf, StrategyDef.fromId(strategy.strategyId()), publishLagDays);
            if (scored.size() >= MIN_BATCH_COVERAGE) {
                LOG.info("BatchFactor: {} stocks scored via batch pipeline", scored.size());
                var result = scored.stream().map(Map.Entry::getKey).toList();
                // 持久化到磁盘缓存
                saveScoreCache(cacheFile, result);
                return result;
            }
            LOG.warn("BatchFactor: only {} results (<{}), falling back to sequential — fundamentals coverage degraded?",
                scored.size(), MIN_BATCH_COVERAGE);
        }

        // 3. 缓存与批量管道均不可用 — 从 FactorEngine 实时计算
        var codes = stockInfoIndex.allCnCodes();
        var scored = new ArrayList<Map.Entry<StockScore, Double>>();

        // 单轮评分缓存: 避免门禁+FactorEngine重复查询同一份H2基本面
        var fundCache = new HashMap<String, List<String>>();

        int total = 0, noId = 0, st = 0, bseExcluded = 0,
            illiquid = 0, gateFail = 0, factorFail = 0;

        for (String code : codes) {
            try {
                total++;
                var identity = stockInfoIndex.getIdentity(code);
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

                double custom = strategy.score(factors);

                var ss = StockScore.fromFactors(code, identity.name(), industryOf(identity), factors);

                scored.add(new AbstractMap.SimpleEntry<>(ss, custom));
            } catch (Exception e) { /* skip */ }
        }

        // 跨行业标准化: 同行业内的PE/PB才有可比性
        if (strategy.applyIndustryNormalization()) {
            applyIndustryNormalization(scored);
        }
        scored.sort(Map.Entry.<StockScore, Double>comparingByValue().reversed());

        LOG.info("ScoreFilter: total={} noId={} st={} bseExcluded={} illiquid={} gateFail={} factorFail={} scored={}",
            total, noId, st, bseExcluded, illiquid, gateFail, factorFail, scored.size());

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

    private List<StockScore> filterValueUniverse(List<StockScore> scores) {
        var result = new ArrayList<StockScore>(scores.size());
        for (var score : scores) {
            if (!UniverseFilter.isBseCode(score.code())) {
                result.add(score);
            }
        }
        return result;
    }

    // ═══════════════════════════════════════════════════════════════
    // 分数缓存 I/O
    // ═══════════════════════════════════════════════════════════════

    private static List<StockScore> loadScoreCache(Path file) {
        try {
            var scores = new ArrayList<StockScore>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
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
        for (int i = 0; i < scored.size(); i++) {
            var e = scored.get(i);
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
                double normalized = e.getValue() * (1 - (deviation - 0.15) * 0.5);
                var s = e.getKey();
                // 排名分与 StockScore.valueScore 必须保持同一口径；否则会出现
                // "排名第1但价值分低于退出阈值"的伪冲突。
                var adjusted = new StockScore(s.code(), s.name(), s.industry(),
                    s.techScore(), s.fundamentalScore(), s.sentimentScore(), s.flowScore(),
                    normalized, s.momentumScore(), s.garpScore(), s.valuationScore(),
                    s.roadmapStage());
                scored.set(i, new AbstractMap.SimpleEntry<>(adjusted, normalized));
            }
        }
    }

    private String industryOf(StockIdentity id) {
        try { return stockInfoIndex.getCore(id).industry(); }
        catch (Exception e) { return ""; }
    }

}
