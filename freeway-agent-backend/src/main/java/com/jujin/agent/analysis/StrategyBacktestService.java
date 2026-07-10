package com.jujin.agent.analysis;

import com.jujin.agent.analysis.BatchScoreEngine.StockScore;
import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.StockInfoIndex;
import com.jujin.agent.data.db.FundamentalsCache;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.NewsCache;
import com.jujin.agent.data.indicator.TechnicalSummary;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 策略回测引擎 — 定期调仓模拟，用于标定/验证评分策略的有效性。
 *
 * <h3>回测方式</h3>
 * <pre>
 * 每 20 个交易日为一个调仓周期：
 * 1. 调仓日收盘，对全量股票计算 point-in-time 评分（只用当日之前的数据）
 * 2. 按策略 score 降序，取 Top N 等权买入
 * 3. 持有到下个调仓日，重复
 * 4. 记录每期 NAV → 累计收益曲线
 * </pre>
 *
 * <h3>支持三种策略独立回测，结果可横向对比</h3>
 *
 * <h3>限制</h3>
 * <ul>
 *   <li>基本面/新闻缓存只有近期数据 → 长周期回测纯技术驱动</li>
 *   <li>不考虑涨跌停无法买入/卖出的情况</li>
 *   <li>假设全部成交价为收盘价</li>
 * </ul>
 */
public final class StrategyBacktestService {

    private static final Logger LOG = LoggerFactory.getLogger(StrategyBacktestService.class);

    private final StockInfoIndex stockInfoIndex;
    private final KlineStore klineStore;
    private final FundamentalsCache fundamentalsCache;
    private final NewsCache newsCache;
    private final SectorHeatService sectorHeatService;
    private final Path appDir;

    // A 股交易成本
    private static final double STAMP_TAX = 0.001;
    private static final double COMMISSION = 0.00025;
    private static final double SLIPPAGE = 0.001;

    // 中证 500 作为基准
    private static final String BENCHMARK_CODE = "000905";

    // 夏普年化因子 = sqrt(252 / rebalanceDays)，用于月频调仓(20天)= sqrt(12.6)=3.55
    private static double sharpeAnnualFactor(int rebalanceDays) {
        return Math.sqrt(252.0 / rebalanceDays);
    }

    @Inject
    public StrategyBacktestService(@Inject("appDir") Path appDir,
                                    StockInfoIndex stockInfoIndex,
                                    KlineStore klineStore,
                                    FundamentalsCache fundamentalsCache,
                                    NewsCache newsCache,
                                    SectorHeatService sectorHeatService) {
        this.appDir = appDir;
        this.stockInfoIndex = stockInfoIndex;
        this.klineStore = klineStore;
        this.fundamentalsCache = fundamentalsCache;
        this.newsCache = newsCache;
        this.sectorHeatService = sectorHeatService;
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /**
     * 运行回测。
     *
     * @param config 回测配置
     */
    public BacktestResult run(BacktestConfig config) {
        LOG.info("Backtest starting: strategy={}, topN={}, rebalance={}d, {}-{}",
            config.strategy, config.topN, config.rebalanceDays, config.startDate, config.endDate);

        stockInfoIndex.ensureLoaded();
        long startTime = System.currentTimeMillis();

        // 生成调仓日期序列
        var rebalanceDates = generateRebalanceDates(config);
        LOG.info("  {} rebalance periods", rebalanceDates.size());

        var periods = new ArrayList<PeriodResult>();
        double cash = 1.0;              // 初始 1 单位现金
        double benchmarkNav = 1.0;
        var holdings = new LinkedHashMap<String, Holding>(); // code → (shares, buyPrice)

        for (int pi = 0; pi < rebalanceDates.size(); pi++) {
            LocalDate rebalDate = rebalanceDates.get(pi);
            LocalDate nextDate = pi + 1 < rebalanceDates.size()
                ? rebalanceDates.get(pi + 1) : config.endDate;

            // 1. 计算此时全量评分
            var scores = computeScoresAsOf(config, rebalDate);
            if (scores.isEmpty()) continue;

            // 2. 取 Top N（含板块分散约束: 同一概念最多入选 topN/10 只）
            var picks = selectWithSectorConstraint(scores, config.topN, config.topN / 10 + 1);
            var pickedCodes = picks.stream().map(StockScore::code).collect(Collectors.toSet());

            // 3. 当前总资产 = 现金 + 持仓市值
            double nav = cash;
            for (var h : holdings.values())
                nav += h.shares * h.buyPrice; // 用买入价计算 = 成本

            // 4. 卖出: 不在新 picks 中的持仓全部卖出
            double sells = 0;
            var toSell = new ArrayList<>(holdings.keySet());
            toSell.removeAll(pickedCodes);
            for (var code : toSell) {
                var h = holdings.remove(code);
                double price = getClosePrice(code, rebalDate);
                if (price <= 0) { // 查不到价格→用最近可用价+警告
                    price = getLastAvailablePrice(code, rebalDate);
                }
                double proceeds = price > 0 ? h.shares * price : h.shares * h.buyPrice;
                double fee = proceeds * (STAMP_TAX + COMMISSION + SLIPPAGE);
                cash += proceeds - fee;
                sells++;
            }

            // 5. 买入: 对新 picks 中等权分配
            int newPicks = (int) picks.stream().filter(p -> !holdings.containsKey(p.code())).count();
            double perStock = newPicks > 0 ? cash / newPicks : 0;
            double buys = 0;
            for (var pick : picks) {
                if (holdings.containsKey(pick.code())) continue;
                double price = getClosePrice(pick.code(), rebalDate);
                if (price <= 0) { // 查不到价格跳过，预算保留在现金中
                    continue;
                }
                double fee = perStock * (COMMISSION + SLIPPAGE);
                double invest = Math.min(perStock - fee, cash);
                if (invest <= 0) continue;
                double shares = invest / price;
                holdings.put(pick.code(), new Holding(shares, price, invest));
                cash -= perStock;
                buys++;
            }

            // 6. 期末: 按收盘价重估持仓
            nav = cash;
            for (var e : holdings.entrySet()) {
                var h = e.getValue();
                double close = getClosePrice(e.getKey(), nextDate);
                if (close > 0) {
                    nav += h.shares * close;
                    h.buyPrice = close; // 下期成本更新
                } else {
                    nav += h.shares * h.buyPrice;
                }
            }
            double prevNav = periods.isEmpty() ? 1.0 : periods.get(periods.size()-1).portfolioNav;
            double periodReturn = prevNav > 0 ? (nav - prevNav) / prevNav : 0;

            // 基准
            double bs = getClosePrice(BENCHMARK_CODE, rebalDate);
            double be = getClosePrice(BENCHMARK_CODE, nextDate);
            double benchReturn = (bs > 0 && be > 0) ? (be - bs) / bs : 0;
            benchmarkNav *= (1 + benchReturn);

            periods.add(new PeriodResult(rebalDate, nav, benchmarkNav,
                new ArrayList<>(pickedCodes), (int)sells, (int)buys,
                periodReturn, benchReturn));
        }

        // 计算绩效指标
        var metrics = computeMetrics(periods, config);

        long elapsed = System.currentTimeMillis() - startTime;
        LOG.info("Backtest done in {}s: return={:.1f}%, bench={:.1f}%, sharpe={:.2f}",
            elapsed / 1000, metrics.totalReturn() * 100, metrics.benchmarkReturn() * 100, metrics.sharpe());

        var result = new BacktestResult(config, periods, metrics);
        persist(result);
        return result;
    }

    /** 读取最近一次回测结果。 */
    public BacktestResult loadLatest() {
        var f = resultFile();
        if (!Files.exists(f)) return null;
        try {
            var json = Files.readString(f);
            return parseResult(json);
        } catch (Exception e) {
            LOG.warn("Failed to load backtest result: {}", e.getMessage());
            return null;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部 — 调仓日期
    // ═══════════════════════════════════════════════════════════════

    private List<LocalDate> generateRebalanceDates(BacktestConfig config) {
        var dates = new ArrayList<LocalDate>();
        LocalDate d = config.startDate;
        int step = 0;
        while (!d.isAfter(config.endDate)) {
            LocalDate adj = toTradingDay(d);
            // 每 N 个交易日取一次（跳过周末和可能的假期）
            if (dates.isEmpty() || step >= config.rebalanceDays) {
                dates.add(adj);
                step = 0;
            }
            d = d.plusDays(1);
            // 只对交易日计数
            if (isTradingDay(d)) step++;
        }
        return dates;
    }

    /** 简单的交易日判断：周一到周五。可扩展到 TradingCalendar。 */
    private static boolean isTradingDay(LocalDate d) {
        int dow = d.getDayOfWeek().getValue();
        return dow >= 1 && dow <= 5;
    }

    /** 调整到最近的交易日（向前找）。 */
    private static LocalDate toTradingDay(LocalDate d) {
        while (!isTradingDay(d)) d = d.minusDays(1);
        return d;
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部 — Point-in-time 评分
    // ═══════════════════════════════════════════════════════════════

    private List<StockScore> computeScoresAsOf(BacktestConfig config, LocalDate asOf) {
        var codes = stockInfoIndex.allCnCodes();
        var scored = new ArrayList<Map.Entry<StockScore, Double>>();

        double[] wDefV = {0.10, 0.60, 0.10, 0.20};
        double[] wDefM = {0.28, 0.20, 0.32, 0.20};
        double[] wDefG = {0.30, 0.40, 0.15, 0.15};

        double[] w = config.weights() != null ? config.weights()
            : switch (config.strategy()) {
                case "momentum" -> wDefM;
                case "garp"      -> wDefG;
                default          -> wDefV;
            };

        for (String code : codes) {
            try {
                double tech = computeTechScoreAsOf(code, asOf);
                double fund = computeFundScoreAsOf(code, asOf);
                double sent = computeSentScoreAsOf(code, asOf);
                double flow = 50;
                var identity = stockInfoIndex.getIdentity(code);

                double customScore = weighted(w, tech, fund, sent, flow);
                double vs = weighted(wDefV, tech, fund, sent, flow);
                double ms = weighted(wDefM, tech, fund, sent, flow);
                double gs = weighted(wDefG, tech, fund, sent, flow);

                var ss = new StockScore(code, identity != null ? identity.name() : "",
                    "", tech, fund, sent, flow, vs, ms, gs);
                scored.add(new AbstractMap.SimpleImmutableEntry<>(ss, customScore));
            } catch (Exception e) { /* skip */ }
        }

        scored.sort(Map.Entry.<StockScore, Double>comparingByValue().reversed());
        return scored.stream().map(Map.Entry::getKey).toList();
    }

    private record ScoredStock(StockScore score, double customScore) {}

    /** 带板块分散约束的选股: 同一概念最多 maxPerSector 只。 */
    private List<StockScore> selectWithSectorConstraint(List<StockScore> sorted, int topN, int maxPerSector) {
        if (maxPerSector <= 0) maxPerSector = 3;
        var result = new ArrayList<StockScore>();
        var sectorCount = new HashMap<String, Integer>();
        for (var s : sorted) {
            if (result.size() >= topN) break;
            var tags = sectorHeatService.getConceptTags(s.code());
            boolean sectorFull = false;
            for (String tag : tags) {
                if (sectorCount.getOrDefault(tag, 0) >= maxPerSector) {
                    sectorFull = true;
                    break;
                }
            }
            if (sectorFull) continue;
            result.add(s);
            for (String tag : tags) {
                sectorCount.merge(tag, 1, Integer::sum);
            }
        }
        return result;
    }

    private double computeTechScoreAsOf(String code, LocalDate asOf) {
        var bars = klineStore.query(code, Market.CN, KlineStore.Period.DAILY,
            asOf.minusDays(300), asOf);
        if (bars == null || bars.size() < 20) return 30;

        var ts = TechnicalSummary.compute(bars);
        if (ts == null) return 30;

        double score = 50;
        if (ts.maAlignment() != null) {
            if (ts.maAlignment().contains("多头")) score += 20;
            else if (ts.maAlignment().contains("空头")) score -= 15;
            else score += 5;
        }
        if (ts.chg5d() != null) {
            double c = ts.chg5d().doubleValue();
            if (c > 5) score += 8; else if (c > 2) score += 6;
            else if (c > 0) score += 3; else if (c < -5) score -= 10;
            else if (c < -2) score -= 5;
        }
        if (ts.chg20d() != null) {
            double c = ts.chg20d().doubleValue();
            if (c > 10) score += 8; else if (c > 5) score += 4;
            else if (c > 0) score += 2; else if (c < -10) score -= 8;
            else if (c < -5) score -= 3;
        }
        if (ts.macdSignal() != null) {
            if (ts.macdSignal().contains("金叉")) score += 10;
            else if (ts.macdSignal().contains("多头持续")) score += 4;
            else if (ts.macdSignal().contains("死叉")) score -= 8;
            else if (ts.macdSignal().contains("空头持续")) score -= 3;
        }
        if (ts.rsi14() != null) {
            double r = ts.rsi14().doubleValue();
            if (r > 55 && r <= 70) score += 6;
            else if (r > 70) score -= 8;
            else if (r > 45) score += 3;
            else if (r < 25) score += 5;
            else if (r < 30) score -= 2;
        }
        if (ts.volDivergence() != null) {
            if (ts.volDivergence().contains("顶背离")) score -= 15;
            else if (ts.volDivergence().contains("底背离")) score += 8;
        }
        if (ts.volRatio() != null) {
            double vr = ts.volRatio().doubleValue();
            if (vr > 2.0) score += 3; else if (vr > 1.2) score += 2;
            else if (vr < 0.5) score -= 3;
        }
        if (ts.bollPosition() != null) {
            if (ts.bollPosition().contains("下轨")) score += 6;
            else if (ts.bollPosition().contains("中轨上方")) score += 3;
            else if (ts.bollPosition().contains("上轨")) score -= 8;
        }
        int hotSignals = 0;
        if (ts.maAlignment() != null && ts.maAlignment().contains("多头")) hotSignals++;
        if (ts.macdSignal() != null && ts.macdSignal().contains("金叉")) hotSignals++;
        if (ts.volRatio() != null && ts.volRatio().doubleValue() > 1.5) hotSignals++;
        if (ts.chg5d() != null && ts.chg5d().doubleValue() > 5) hotSignals++;
        if (hotSignals >= 3) score -= 10;

        return Math.max(0, Math.min(100, score));
    }

    private double computeFundScoreAsOf(String code, LocalDate asOf) {
        String cached = fundamentalsCache.query(code, asOf);
        if (cached == null || cached.isBlank()) return 40;
        double score = 50;
        double roe = extractDouble(cached, "ROE:");
        double netProfit = extractDouble(cached, "净利:");
        double revenue = extractDouble(cached, "营收:");
        if (roe > 20) score += 25; else if (roe > 15) score += 18;
        else if (roe > 10) score += 10; else if (roe > 5) score += 3;
        else if (roe > 0) score -= 5; else score -= 15;
        double netYi = netProfit / 100_000_000;
        if (netYi > 100) score += 15; else if (netYi > 20) score += 10;
        else if (netYi > 5) score += 5; else if (netYi > 0) score += 1;
        else score -= 10;
        double revYi = revenue / 100_000_000;
        if (revYi > 1000) score += 8; else if (revYi > 100) score += 5;
        else if (revYi > 10) score += 2;
        return Math.max(0, Math.min(100, score));
    }

    private double computeSentScoreAsOf(String code, LocalDate asOf) {
        var news = newsCache.query(code, asOf);
        if (news == null || news.isEmpty()) return 50;
        double score = 50;
        int total = news.size();
        int positive = 0, negative = 0;
        for (String item : news) {
            String lower = item.toLowerCase();
            if (containsAny(lower, "涨停","大涨","突破","利好","增长","盈利","中标","合同","创新高")) positive++;
            if (containsAny(lower, "跌停","大跌","亏损","利空","减持","违规","处罚","立案","风险")) negative++;
        }
        if (total >= 10) score += 15; else if (total >= 5) score += 10; else if (total >= 2) score += 5;
        double posRatio = total > 0 ? (double) positive / total : 0;
        double negRatio = total > 0 ? (double) negative / total : 0;
        if (posRatio > 0.5) score += 20; else if (posRatio > 0.3) score += 10; else if (posRatio > 0.1) score += 3;
        if (negRatio > 0.3) score -= 15; else if (negRatio > 0.1) score -= 5;
        return Math.max(0, Math.min(100, score));
    }

    private static boolean containsAny(String text, String... keywords) {
        for (var kw : keywords) if (text.contains(kw)) return true;
        return false;
    }

    private static double extractDouble(String text, String prefix) {
        if (text == null) return 0;
        int idx = text.indexOf(prefix); if (idx < 0) return 0;
        int start = idx + prefix.length();
        while (start < text.length() && (text.charAt(start) == ' ' || text.charAt(start) == ':')) start++;
        var sb = new StringBuilder();
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isDigit(c) || c == '.' || c == '-') sb.append(c); else break;
        }
        try { return Double.parseDouble(sb.toString()); } catch (NumberFormatException e) { return 0; }
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部 — 价格查询
    // ═══════════════════════════════════════════════════════════════

    private double getClosePrice(String code, LocalDate date) {
        try {
            var bars = klineStore.query(code, Market.CN, KlineStore.Period.DAILY, date, date);
            if (bars != null && !bars.isEmpty()) {
                return bars.get(bars.size() - 1).close().doubleValue();
            }
        } catch (Exception ignored) {}
        return 0;
    }

    /** 获取指定日期之前最近的有效收盘价（最多回查 10 天）。 */
    private double getLastAvailablePrice(String code, LocalDate date) {
        for (int i = 1; i <= 10; i++) {
            double p = getClosePrice(code, date.minusDays(i));
            if (p > 0) return p;
        }
        return 0;
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部 — 交易日
    // ═══════════════════════════════════════════════════════════════

    private LocalDate adjustToTradingDay(LocalDate date) {
        // 简化: 跳过周末
        if (date.getDayOfWeek().getValue() > 5) {
            return date.minusDays(date.getDayOfWeek().getValue() - 5);
        }
        return date;
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部 — 绩效指标
    // ═══════════════════════════════════════════════════════════════

    private BacktestMetrics computeMetrics(List<PeriodResult> periods, BacktestConfig config) {
        if (periods.isEmpty()) return new BacktestMetrics(0, 0, 0, 0, 0, 0, 0);

        double totalReturn = (periods.get(periods.size()-1).portfolioNav - 1.0);
        double benchReturn = (periods.get(periods.size()-1).benchmarkNav - 1.0);

        // 年化
        long days = java.time.temporal.ChronoUnit.DAYS.between(config.startDate, config.endDate);
        double years = Math.max(days / 365.0, 0.1);
        double annReturn = Math.pow(1 + totalReturn, 1 / years) - 1;

        // 夏普 (无风险利率 2.5%，使用样本标准差)
        double riskFree = 0.025;
        var returns = periods.stream().mapToDouble(PeriodResult::periodReturn).toArray();
        int n = returns.length;
        double avgReturn = Arrays.stream(returns).average().orElse(0);
        double variance = n > 1 ? Arrays.stream(returns).map(r -> Math.pow(r - avgReturn, 2)).sum() / (n - 1) : 0;
        double stdReturn = Math.sqrt(variance);
        // 年化因子: 因调仓频率为每 N 天一次，年化 = sqrt(252 / rebalanceDays)
        double annualFactor = sharpeAnnualFactor(config.rebalanceDays());
        // 年化夏普 = (期均收益 * 年化期数 - 无风险) / (期标准差 * sqrt(年化期数))
        double periodsPerYear = 252.0 / config.rebalanceDays();
        double sharpe = stdReturn > 0
            ? (avgReturn * periodsPerYear - riskFree) / (stdReturn * annualFactor) : 0;

        // 最大回撤
        double peak = 1.0, maxDd = 0;
        for (var p : periods) {
            if (p.portfolioNav > peak) peak = p.portfolioNav;
            double dd = (peak - p.portfolioNav) / peak;
            if (dd > maxDd) maxDd = dd;
        }

        // 胜率
        long wins = periods.stream().filter(p -> p.periodReturn > 0).count();
        double winRate = (double) wins / periods.size();

        // Alpha
        double alpha = annReturn - (riskFree + (benchReturn / years - riskFree) * 0.8); // beta=0.8 假设

        return new BacktestMetrics(
            Math.round(totalReturn * 10000) / 10000.0,
            Math.round(annReturn * 10000) / 10000.0,
            Math.round(benchReturn * 10000) / 10000.0,
            Math.round(alpha * 10000) / 10000.0,
            Math.round(sharpe * 100) / 100.0,
            Math.round(maxDd * 10000) / 10000.0,
            Math.round(winRate * 1000) / 1000.0);
    }

    private static double weighted(double[] w, double t, double f, double s, double fl) {
        return Math.max(0, Math.min(100, t * w[0] + f * w[1] + s * w[2] + fl * w[3]));
    }

    // ═══════════════════════════════════════════════════════════════
    // 持久化
    // ═══════════════════════════════════════════════════════════════

    private void persist(BacktestResult result) {
        try {
            var f = resultFile();
            Files.createDirectories(f.getParent());
            Files.writeString(f, JsonUtils.stringify(result.toJson()));
        } catch (Exception e) {
            LOG.warn("Failed to persist backtest result: {}", e.getMessage());
        }
    }

    private Path resultFile() {
        return appDir.resolve("diagnosis/backtest/latest_result.json");
    }

    private BacktestResult parseResult(String json) {
        var obj = JsonUtils.parseObject(json);
        // 简化的解析 — 主要为了前端展示
        return null; // TODO: 完整反序列化
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据模型
    // ═══════════════════════════════════════════════════════════════

    /** 回测配置。 */
    public record BacktestConfig(
        String strategy,        // "value" | "momentum" | "garp"
        int topN,               // 持仓数量
        int rebalanceDays,      // 调仓频率（交易日）
        LocalDate startDate,
        LocalDate endDate,
        double[] weights        // 自定义权重 [tech,fund,sent,flow]，null=使用默认
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("strategy", strategy); m.put("topN", topN);
            m.put("rebalanceDays", rebalanceDays);
            m.put("startDate", startDate.toString()); m.put("endDate", endDate.toString());
            if (weights != null) m.put("weights", Arrays.toString(weights));
            return m;
        }
    }

    /** 调仓期结果。 */
    public record PeriodResult(
        LocalDate date,
        double portfolioNav,
        double benchmarkNav,
        List<String> holdings,
        int sells,
        int buys,
        double periodReturn,
        double benchReturn
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("date", date.toString());
            m.put("portfolioNav", Math.round(portfolioNav * 10000) / 10000.0);
            m.put("benchmarkNav", Math.round(benchmarkNav * 10000) / 10000.0);
            m.put("holdings", holdings); m.put("trades", sells + buys);
            m.put("periodReturn", Math.round(periodReturn * 10000) / 10000.0);
            m.put("benchReturn", Math.round(benchReturn * 10000) / 10000.0);
            return m;
        }
    }

    /** 绩效指标。 */
    public record BacktestMetrics(
        double totalReturn,
        double annualizedReturn,
        double benchmarkReturn,
        double alpha,
        double sharpe,
        double maxDrawdown,
        double winRate
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("totalReturn", totalReturn);
            m.put("annualizedReturn", annualizedReturn);
            m.put("benchmarkReturn", benchmarkReturn);
            m.put("alpha", alpha); m.put("sharpe", sharpe);
            m.put("maxDrawdown", maxDrawdown); m.put("winRate", winRate);
            return m;
        }
    }

    /** 完整回测结果。 */
    public record BacktestResult(
        BacktestConfig config,
        List<PeriodResult> periods,
        BacktestMetrics metrics
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("config", config.toJson());
            m.put("metrics", metrics.toJson());
            m.put("periods", periods.stream().map(PeriodResult::toJson).toList());
            return m;
        }
    }

    /** 持仓记录。 */
    private static class Holding {
        double shares;
        double buyPrice;
        double costBasis;
        Holding(double shares, double price, double cost) {
            this.shares = shares; this.buyPrice = price; this.costBasis = cost;
        }
    }
}
