package com.jujin.harness.strategy.garp;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;

import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.harness.strategy.StockFactors;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.ScoringProfile;
import com.jujin.harness.strategy.GateRules;
import com.jujin.harness.strategy.policy.ExitRule;
import com.jujin.harness.strategy.policy.TimingPolicy;
import com.jujin.harness.strategy.policy.TradingStrategy;
import java.time.LocalDate;
import java.util.*;

/**
 * GARP 策略 — 成长+估值平衡。
 *
 * <p>出场通过 {@link ExitRule} 列表组合（止盈/时间止损/信号反转）。
 * 路线图阶段离场 + 月度换股审视保留为策略特有逻辑。
 * 入场为最小手数底仓, 加仓/止损/移动止盈由 BacktestPortfolio 统一管理。
 */
public final class GarpStrategy implements TradingStrategy {

    private final GarpTradeParams tp;
    private final TimingPolicy timing;
    private final List<ExitRule> exitRules;

    /** 策略定义 (评分入口 score + 规范 id)。 */
    private final ScoringProfile def = ScoringProfile.GARP;

    public GarpStrategy(GarpParams params) {
        this.tp = params.trade();
        this.timing = params.timing();
        this.exitRules = List.of(
            new ExitRule.TimeStop(tp.maxHoldingCalendarDays()),
            new ExitRule.SignalReversal(tp.scoreFloor(), StockScore::garpScore));
    }

    public GarpStrategy() {
        this(GarpParams.defaults());
    }

    @Override public String strategyId() { return def.id(); }

    @Override public double score(StockFactors factors) { return def.score(factors); }

    /** 与批量面板同口径：GARP 也走价值质量门，避免串行回退把无财报股票放进来。 */
    @Override public boolean gatesPass(List<String> fundLines) {
        return GateRules.valueQualityPass(fundLines);
    }

    @Override public java.util.function.Predicate<com.jujin.harness.strategy.FactorPanel.Row>
            panelGate() { return row -> row.valueGatePass(); }

    /** 入场为有意义的首仓(单票上限×此比例), 加仓由 BacktestPortfolio 金字塔接管。 */
    private static final double FIRST_ENTRY_RATIO = 0.5;

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash,
                                 List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();
        var heldCodes = holdingCodes(holdings);
        int targetCount = timing.targetCount(snapshot.timingScore(), snapshot.benchmarkDrawdown60d());

        // 择时降仓
        if (targetCount == 1 && holdings.size() > 1) {
            holdings.stream()
                .sorted(Comparator.comparingDouble(p -> {
                    var s = findScore(p.code(), todayRanked);
                    return s.map(stock -> -stock.garpScore()).orElse(0.0);
                }))
                .skip(1)
                .forEach(pos -> orders.add(new Order.Exit(pos.code(), ExitReason.MANUAL,
                    "择时降仓 评分" + Math.round(snapshot.timingScore()))));
        }

        // 出场：ExitRule 列表 + 路线图离场 + 月度换股
        for (Position pos : holdings) {
            if (orders.stream().anyMatch(o -> o instanceof Order.Exit e && e.code().equals(pos.code())))
                continue;

            var score = findScore(pos.code(), todayRanked);
            boolean ruleExited = false;
            for (var rule : exitRules) {
                var exit = rule.check(pos, score, snapshot, date);
                var e = exit.orElse(null); if (e != null) { orders.add(e); ruleExited = true; break; }
            }
            if (ruleExited) continue;

            // 艾古路线图：出货/混沌期 → 强制离场
            var sc = score.orElse(null);
            if (sc != null && sc.roadmapStage() < 10) {
                orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                    "路线图出货期 阶段" + Math.round(sc.roadmapStage())));
                continue;
            }

            // 月度换股审视：评分差 > replaceDelta 则替换
            int tradeDays = countTradingDays(pos.entryDate(), date);
            if (tradeDays >= tp.minHoldingTradingDays() && tradeDays % tp.reviewIntervalTradingDays() == 0) {
                var better = findReplacement(pos, todayRanked, heldCodes);
                var b = better.orElse(null);
                if (b != null) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.RANK_DECLINE,
                        "月度升级: " + b.code()));
                    double price = snapshot.price(b.code());
                    if (price > 0) {
                        int lots = targetLots(snapshot, holdings, availableCash, price);
                        double cash = lots * 100 * price;
                        orders.add(new Order.Enter(b.code(), b.name(), cash, price,
                            "GARP升级 " + Math.round(b.garpScore()), (int)Math.round(b.garpScore()), lots));
                    }
                    heldCodes.remove(pos.code());
                    heldCodes.add(b.code());
                }
            }
        }

        var exited = new HashSet<String>();
        orders.stream().filter(Order.Exit.class::isInstance).map(Order.Exit.class::cast)
            .forEach(o -> exited.add(o.code()));

        // 入场
        int maxHold = Math.min(tp.holdCount(), targetCount);
        int slots = maxHold - holdings.size() + exited.size();
        for (StockScore s : todayRanked) {
            if (slots <= 0) break;
            if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
            if (s.garpScore() < tp.entryGate()) break;
            if (s.valuationScore() <= 0) continue;
            if (maxHold > 0 && industryRatio(s.industry(), heldCodes, todayRanked) >= 0.40) continue;
            double price = snapshot.price(s.code());
            if (price <= 0) continue;
            // 分时一票否决(日线代理): 出货日不建仓
            if (snapshot.isTrapDay(s.code())) continue;
            int lots = targetLots(snapshot, holdings, availableCash, price);
            double cash = lots * 100 * price;
            orders.add(new Order.Enter(s.code(), s.name(), cash, price,
                String.format("GARP%.0f", s.garpScore()), (int)s.garpScore(), lots));
            slots--;
        }
        return orders;
    }

    /** 首仓手数 = 净值 × 单票上限 × 首仓比例 / 价格, 整手向下取整(至少1手)。 */
    private static int targetLots(MarketSnapshot snapshot, List<Position> holdings,
                                   double availableCash, double price) {
        double nav = nav(holdings, availableCash);
        return (int) Math.max(1, Math.floor(
            nav * (15.0 / 100.0) * FIRST_ENTRY_RATIO / price / 100));
    }

    private Optional<StockScore> findReplacement(Position pos, List<StockScore> ranked, Set<String> held) {
        var cur = findScore(pos.code(), ranked);
        if (cur.isEmpty()) return Optional.empty();
        double curScore = cur.get().garpScore();
        for (StockScore s : ranked) {
            if (held.contains(s.code())) continue;
            if (s.garpScore() - curScore > tp.replaceDelta()) return Optional.of(s);
        }
        return Optional.empty();
    }

    private static double nav(List<Position> holdings, double cash) {
        return cash + holdings.stream().mapToDouble(Position::marketValue).sum();
    }

    private static Optional<StockScore> findScore(String code, List<StockScore> ranked) {
        return ranked.stream().filter(s -> s.code().equals(code)).findFirst();
    }

    private static Set<String> holdingCodes(List<Position> holdings) {
        var s = new HashSet<String>(); holdings.forEach(p -> s.add(p.code())); return s;
    }

    private static double industryRatio(String industry, Set<String> heldCodes, List<StockScore> ranked) {
        if (industry == null || industry.isEmpty() || heldCodes.isEmpty()) return 0;
        long same = heldCodes.stream().filter(c ->
            ranked.stream().anyMatch(s -> s.code().equals(c) && industry.equals(s.industry()))).count();
        return (double) same / Math.max(1, heldCodes.size());
    }

    private static int countTradingDays(LocalDate from, LocalDate to) {
        int count = 0; LocalDate d = from;
        while (!d.isAfter(to)) { if (TradingCalendar.isTradingDay(d, Market.CN)) count++; d = d.plusDays(1); }
        return count;
    }
}
