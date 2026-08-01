package com.jujin.agent.backtest.trade;

import com.jujin.agent.backtest.MarketSnapshot;
import com.jujin.agent.backtest.Position;
import com.jujin.agent.backtest.StrategyParams;
import com.jujin.agent.backtest.StrategyParams.TradeParams;
import com.jujin.agent.backtest.StrategyParams.TimingPolicy;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.TradingCalendar;
import com.jujin.agent.strategy.StockScore;
import com.jujin.agent.strategy.StrategyDef;

import java.time.LocalDate;
import java.util.*;

/**
 * GARP 策略 — 成长+估值平衡。
 *
 * <p>出场通过 {@link ExitRule} 列表组合（止盈/时间止损/信号反转）。
 * 路线图阶段离场 + 月度换股审视保留为策略特有逻辑。
 * 入场规模由 {@link ScoreTieredSizer#garp} 计算。
 */
public final class GarpStrategy implements TradingStrategy {

    private final TradeParams tp;
    private final TimingPolicy timing;
    private final List<ExitRule> exitRules;
    private final Sizer sizer;

    public GarpStrategy(TradeParams tradeParams, TimingPolicy timingPolicy) {
        this.tp = tradeParams;
        this.timing = timingPolicy;
        this.exitRules = List.of(
            new ExitRule.TakeProfit(tp.takeProfit()),
            new ExitRule.TimeStop(tp.maxHolding()),
            new ExitRule.SignalReversal(tp.scoreFloor(), StockScore::garpScore));
        this.sizer = ScoreTieredSizer.garp();
    }

    public GarpStrategy() {
        this(StrategyParams.garp().trade(), StrategyParams.garp().timing());
    }

    @Override public StrategyDef definition() { return StrategyDef.GARP; }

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
                    String.format("择时降仓 评分%.0f", snapshot.timingScore()))));
        }

        // 出场：ExitRule 列表 + 路线图离场 + 月度换股
        for (Position pos : holdings) {
            if (orders.stream().anyMatch(o -> o instanceof Order.Exit e && e.code().equals(pos.code())))
                continue;

            var score = findScore(pos.code(), todayRanked);
            boolean ruleExited = false;
            for (var rule : exitRules) {
                var exit = rule.check(pos, score, snapshot, date);
                if (exit.isPresent()) { orders.add(exit.get()); ruleExited = true; break; }
            }
            if (ruleExited) continue;

            // 艾古路线图：出货/混沌期 → 强制离场
            if (score.isPresent() && score.get().roadmapStage() < 10) {
                orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                    "路线图出货期 阶段" + Math.round(score.get().roadmapStage())));
                continue;
            }

            // 月度换股审视：评分差 > replaceDelta 则替换
            int tradeDays = countTradingDays(pos.entryDate(), date);
            if (tradeDays >= tp.minHolding() && tradeDays % tp.reviewInterval() == 0) {
                var better = findReplacement(pos, todayRanked, heldCodes);
                if (better.isPresent()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.RANK_DECLINE,
                        "月度升级: " + better.get().code()));
                    double price = snapshot.price(better.get().code());
                    if (price > 0) {
                        double cash = sizer.size(better.get(), snapshot, availableCash,
                            nav(holdings, availableCash), holdings.size());
                        orders.add(new Order.Enter(better.get().code(), better.get().name(), cash, price,
                            "GARP升级 " + Math.round(better.get().garpScore()), (int)Math.round(better.get().garpScore())));
                    }
                    heldCodes.remove(pos.code());
                    heldCodes.add(better.get().code());
                }
            }
        }

        var exited = new HashSet<String>();
        orders.stream().filter(o -> o instanceof Order.Exit)
            .forEach(o -> exited.add(((Order.Exit) o).code()));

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
            double cash = sizer.size(s, snapshot, availableCash,
                nav(holdings, availableCash), holdings.size());
            orders.add(new Order.Enter(s.code(), s.name(), cash, price,
                String.format("GARP%.0f", s.garpScore()), (int)s.garpScore()));
            slots--;
        }
        return orders;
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
