package com.jujin.agent.backtest;

import com.jujin.agent.strategy.StockScore;
import com.jujin.agent.strategy.FactorEngine;
import com.jujin.agent.strategy.StockFactors;
import com.jujin.agent.strategy.Factor;
import com.jujin.agent.strategy.SectorHeatService;
import com.jujin.agent.strategy.StrategyDef;
import com.jujin.agent.strategy.CounterStrikeDetector;
import com.jujin.agent.strategy.VolumeProfileEngine;
import com.jujin.agent.strategy.VolumePriceClassifier;
import com.jujin.agent.backtest.trade.Order;
import com.jujin.agent.backtest.trade.TradingStrategy;
import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.TradingCalendar;
import com.jujin.agent.data.db.FinDataStore;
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

    /** 评分刷新间隔（交易日），可配置。动量 5天/价值 20天/GARP 10天 */
    private int scoreRefreshInterval = 5;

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
        this.strategy = strategy;
        this.stockInfoIndex = stockInfoIndex;
        this.factorEngine = factorEngine;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.sectorHeatService = sectorHeatService;
    }

    public ScoringSignalProvider withRefreshInterval(int days) {
        this.scoreRefreshInterval = days;
        return this;
    }

    /** 创建新实例同时继承数据依赖 — 供回测引擎多日期复用。 */
    public ScoringSignalProvider freshCopy() {
        return new ScoringSignalProvider(strategy, stockInfoIndex,
            factorEngine, klineStore, finDataStore, sectorHeatService);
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

        return strategy.evaluate(date, snapshot, holdings, availableCash, ranked);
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
        // 1. 持久化缓存: 按(strategy, date)分片, 旧日期永久有效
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
                    k -> finDataStore.queryHistory(k, asOf, 90, 16));

                // 价值型门禁
                if (def == StrategyDef.VALUE) {
                    if (!qualityGateOk(fundLines)) { gateFail++; continue; }
                    if (!scaleGateOk(fundLines)) { gateFail++; continue; }
                }
                if (def == StrategyDef.MOMENTUM && !momentumGateOk(fundLines)) { gateFail++; continue; }

                StockFactors factors = factorEngine.compute(identity, asOf, fundLines);

                // 质量闸门
                if (factors.available() < 3) { factorFail++; continue; }

                // 策略专有因子: VALUE/GARP 跑逆击+供应消耗, Momentum 不需要
                if (def == StrategyDef.VALUE || def == StrategyDef.GARP) {
                    addValueFactors(factors, identity, asOf);
                }

                double custom = def.score(factors);

                double tech = factors.get(Factor.MOMENTUM);
                double fund = mean(factors, Factor.ROE, Factor.GROSS_MARGIN,
                    Factor.NET_MARGIN, Factor.STABILITY, Factor.CURRENT_RATIO);
                double sent = factors.get(Factor.SENTIMENT);
                double flow = factors.get(Factor.FLOW);

                double vs = StrategyDef.VALUE.score(factors);
                double ms = StrategyDef.MOMENTUM.score(factors);
                double gs = StrategyDef.GARP.score(factors);
                double valScore = cheapness(factors);

                double roadmap = factors.has(Factor.ROADMAP) ? factors.get(Factor.ROADMAP) : 10;
                var ss = new StockScore(code, identity.name(),
                    "", tech, fund, sent, flow, vs, ms, gs, valScore, roadmap);
                scored.add(new AbstractMap.SimpleEntry<>(ss, custom));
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

    /**
     * 基本面质量闸门 — 六维交叉验证, 三层拦截:
     *   1. ROE 为负 / 连续负 → 不赚钱, 排除
     *   2. 利润崩塌 (YoY -30%×2) → 在变烂, 排除
     *   3. 现金质量 < 0.3 → 利润无现金支撑, 排除
     *   4. 杠杆 > 10 倍 → 高杠杆赌博, 排除
     */
    private boolean qualityGateOk(List<String> lines) {
        if (lines.size() < 2) return true;
        try {
            record Q(LocalDate d, double profit, double roe,
                     double opcf, double eps, double ta, double te) {}
            var quarters = new ArrayList<Q>();
            for (String line : lines) {
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                String ds = o.getString("reportDate");
                if (ds == null) continue;
                quarters.add(new Q(
                    LocalDate.parse(ds.substring(0, 10)),
                    dbl(o, "netProfit"), dbl(o, "roe"),
                    dbl(o, "opCashFlowPerShare"), dbl(o, "eps"),
                    dbl(o, "totalAssets"), dbl(o, "totalEquity")
                ));
            }
            if (quarters.size() < 2) return true;
            quarters.sort((a, b) -> a.d.compareTo(b.d));
            var latest = quarters.get(quarters.size() - 1);

            // 1. ROE 最近一期为负 → 拒绝
            if (latest.roe <= 0) return false;

            // 2. ROE 连续两期为负 → 拒绝
            int negStreak = 0;
            for (int i = quarters.size() - 1; i >= 0; i--) {
                if (quarters.get(i).roe <= 0) negStreak++; else break;
            }
            if (negStreak >= 2) return false;

            // 3. 净利润 YoY 同比跌幅 >30%×2 → 拒绝
            int bigDeclines = 0;
            for (int i = quarters.size() - 1; i >= 0; i--) {
                var cur = quarters.get(i);
                int mmdd = cur.d.getMonthValue() * 100 + cur.d.getDayOfMonth();
                for (int j = i - 1; j >= 0; j--) {
                    var prev = quarters.get(j);
                    if (prev.d.getMonthValue() * 100 + prev.d.getDayOfMonth() == mmdd && prev.profit > 0) {
                        if ((cur.profit - prev.profit) / prev.profit < -0.30) bigDeclines++;
                        break;
                    }
                }
            }
            if (bigDeclines >= 2) return false;

            // 4. 现金质量: opCFps/eps < 0.3 → 利润无现金支撑 (opcf=0 视为缺数据跳过)
            if (latest.eps > 0 && latest.opcf != 0) {
                if (latest.opcf / latest.eps < 0.3) return false;
            }

            // 5. 杠杆: totalAssets/totalEquity > 10 → 极高杠杆
            if (latest.ta > 0 && latest.te > 0) {
                if (latest.ta / latest.te > 10) return false;
            }

            return true;
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * 动量策略轻量质量闸门 — 排除亏损股和高杠杆垃圾股，
     * 但不做深度基本面审查(保持趋势跟随的敏捷性)。
     */
    private boolean momentumGateOk(List<String> lines) {
        if (lines.size() < 1) return true;
        try {
            for (String line : lines.subList(0, Math.min(2, lines.size()))) {
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                if (o == null) continue;
                Double roe = dbl(o, "roe");
                Double debt = dbl(o, "debtRatio");
                // ROE < -10% → 巨亏股,排除
                if (roe != null && roe < -10) return false;
                // 负债率 > 80% → 极高杠杆,排除
                if (debt != null && debt > 80) return false;
            }
            return true;
        } catch (Exception e) {
            return true;
        }
    }

    /**
     * 价值策略规模闸门 — 需连续两年营收>50亿,防止一次性暴利小微盘混入。
     * 无数据时不拦截(回退到因子层面由SCALE权重判断)。
     */
    private boolean scaleGateOk(List<String> lines) {
        if (lines.size() < 2) return true;
        try {
            // 找最近两份年报的营收
            var annualRevs = new ArrayList<Double>();
            for (String line : lines) {
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                String ds = o.getString("reportDate");
                if (ds == null) continue;
                if (!ds.substring(5, 10).equals("12-31")) continue;
                Double rev = dbl(o, "revenue");
                if (rev != null && rev > 0) annualRevs.add(rev);
            }
            // 百亿营收是价值底仓底线
            if (annualRevs.isEmpty()) return true;
            // 仅1份年报时门槛提到200亿(防一次性暴利小微盘)
            if (annualRevs.size() == 1) return annualRevs.get(0) >= 20_000_000_000.0;
            // 多份年报:全部必须>100亿
            for (double rev : annualRevs) {
                if (rev < 10_000_000_000.0) return false;
            }
            return true;
        } catch (Exception e) { return true; }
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

    private static double mean(StockFactors f, Factor... fs) {
        double s = 0;
        for (var x : fs) s += f.get(x);
        return s / fs.length;
    }

    private static double cheapness(StockFactors f) {
        double sum = 0;
        int n = 0;
        if (f.has(Factor.PE)) { sum += 100 - f.get(Factor.PE); n++; }
        if (f.has(Factor.PB)) { sum += 100 - f.get(Factor.PB); n++; }
        return n == 0 ? 50 : sum / n;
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
