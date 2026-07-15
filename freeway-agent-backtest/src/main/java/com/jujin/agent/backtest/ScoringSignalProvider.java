package com.jujin.agent.backtest;

import com.jujin.agent.strategy.StockScore;
import com.jujin.agent.strategy.FactorEngine;
import com.jujin.agent.strategy.StockFactors;
import com.jujin.agent.strategy.Factor;
import com.jujin.agent.strategy.SectorHeatService;
import com.jujin.agent.strategy.StrategyDef;
import com.jujin.agent.backtest.trade.Order;
import com.jujin.agent.backtest.trade.TradingStrategy;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.TradingCalendar;
import com.jujin.agent.data.db.FundamentalsCache;
import com.jujin.agent.data.db.KlineStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
    private final FundamentalsCache fundamentalsCache;
    private final SectorHeatService sectorHeatService;

    /** 评分刷新间隔（交易日），可配置。动量 5天/价值 20天/GARP 10天 */
    private int scoreRefreshInterval = 5;

    /** 评分缓存 — 避免每个交易日都重新评分全量 5000+ 股票 */
    private LocalDate scoreCacheDate;
    private List<StockScore> scoreCache;

    public ScoringSignalProvider(TradingStrategy strategy, StockInfoIndex stockInfoIndex,
                                  FactorEngine factorEngine,
                                  KlineStore klineStore,
                                  FundamentalsCache fundamentalsCache,
                                  SectorHeatService sectorHeatService) {
        this.strategy = strategy;
        this.stockInfoIndex = stockInfoIndex;
        this.factorEngine = factorEngine;
        this.klineStore = klineStore;
        this.fundamentalsCache = fundamentalsCache;
        this.sectorHeatService = sectorHeatService;
    }

    public ScoringSignalProvider withRefreshInterval(int days) {
        this.scoreRefreshInterval = days;
        return this;
    }

    /** 创建新实例同时继承数据依赖 — 供回测引擎多日期复用。 */
    public ScoringSignalProvider freshCopy() {
        return new ScoringSignalProvider(strategy, stockInfoIndex,
            factorEngine, klineStore, fundamentalsCache, sectorHeatService);
    }

    /** 返回关联的策略定义。 */
    public StrategyDef definition() { return strategy.definition(); }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash) {
        List<StockScore> ranked;
        if (scoreCacheDate == null || tradingDaysBetween(scoreCacheDate, date) >= scoreRefreshInterval) {
            ranked = computeScoresAsOf(date);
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
        var codes = stockInfoIndex.allCnCodes();
        var def = strategy.definition();
        var scored = new ArrayList<Map.Entry<StockScore, Double>>();

        for (String code : codes) {
            try {
                var identity = stockInfoIndex.getIdentity(code);
                if (identity == null) continue;
                // 跳过 ST/*ST/退市
                if (UniverseFilter.isStStock(identity.name())) continue;
                // 流动性门槛: 日均成交额 <1000万 → 无法实盘交易
                if (!UniverseFilter.isLiquid(code, asOf, klineStore)) continue;
                // 价值型：基本面质量闸门（利润崩塌 / ROE 为负的低质"假便宜"股）
                if (def == StrategyDef.VALUE && !qualityGateOk(code, asOf)) continue;
                // 价值型：规模闸门 — 营收<50亿不是百亿龙头,排除
                if (def == StrategyDef.VALUE && !scaleGateOk(code, asOf)) continue;
                if (def == StrategyDef.MOMENTUM && !momentumGateOk(code, asOf)) continue;
                var sid = identity;
                StockFactors factors = factorEngine.compute(sid, asOf);

                // 质量闸门
                if (factors.available() < 3) continue;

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

        if (LOG.isInfoEnabled() && !scored.isEmpty()) {
            String top = scored.stream().limit(10)
                .map(en -> String.format("%s(%s)=%.1f", en.getKey().code(),
                    en.getKey().name(), en.getValue()))
                .collect(Collectors.joining(", "));
            LOG.info("选股@{} 策略[{}] 全市场{}只评分完成, Top10(综合分): {}",
                asOf, def.id(), scored.size(), top);
        }

        return scored.stream().map(Map.Entry::getKey).toList();
    }

    /**
     * 基本面质量闸门 — 六维交叉验证, 三层拦截:
     *   1. ROE 为负 / 连续负 → 不赚钱, 排除
     *   2. 利润崩塌 (YoY -30%×2) → 在变烂, 排除
     *   3. 现金质量 < 0.3 → 利润无现金支撑, 排除
     *   4. 杠杆 > 10 倍 → 高杠杆赌博, 排除
     */
    private boolean qualityGateOk(String code, LocalDate asOf) {
        var lines = fundamentalsCache.queryHistory(code, asOf, 90, 8);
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
    private boolean momentumGateOk(String code, LocalDate asOf) {
        var lines = fundamentalsCache.queryHistory(code, asOf, 90, 4);
        if (lines.size() < 1) return true; // 无数据不拦截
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
    private boolean scaleGateOk(String code, LocalDate asOf) {
        var lines = fundamentalsCache.queryHistory(code, asOf, 90, 8);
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
}
