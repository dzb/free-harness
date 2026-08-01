package com.jujin.agent.backtest.trade;

import com.jujin.agent.backtest.MarketSnapshot;
import com.jujin.agent.backtest.Position;
import com.jujin.agent.backtest.StrategyParams;
import com.jujin.agent.backtest.StrategyParams.TradeParams;
import com.jujin.agent.backtest.StrategyParams.TimingPolicy;
import com.jujin.agent.strategy.StockScore;
import com.jujin.agent.strategy.StrategyDef;

import java.time.LocalDate;
import java.util.*;

/**
 * 动量型策略 — 趋势在哪就持有多久。
 *
 * <p>出场规则通过 {@link ExitRule} 列表组合（止损/止盈/信号反转）。
 * 趋势衰减和去弱留强为动量策略特有逻辑，保留内联。
 * 入场规模由 {@link ScoreTieredSizer} 计算。
 */
public final class MomentumStrategy implements TradingStrategy {

    private final TradeParams tp;
    private final TimingPolicy timing;

    /** 可组合的出场规则。 */
    private final List<ExitRule> exitRules;

    /** 入场规模器。 */
    private final Sizer sizer;

    /** 记录入场时的动量分, 用于趋势衰减出场判断。 */
    private final Map<String, Double> entryMomentum = new HashMap<>();

    public MomentumStrategy(TradeParams tradeParams, TimingPolicy timingPolicy) {
        this.tp = tradeParams;
        this.timing = timingPolicy;
        this.exitRules = List.of(
            new ExitRule.StopLoss(tp.stopLoss()),
            new ExitRule.TakeProfit(tp.takeProfit()),
            new ExitRule.SignalReversal(tp.signalFloor(), StockScore::momentumScore));
        this.sizer = ScoreTieredSizer.momentum();
    }

    public MomentumStrategy() {
        this(StrategyParams.momentum().trade(), StrategyParams.momentum().timing());
    }

    @Override public StrategyDef definition() { return StrategyDef.MOMENTUM; }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash,
                                 List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();
        var heldCodes = holdingCodes(holdings);

        int targetCount = snapshot.trendRegime() == 2 ? tp.holdCount() : 0;

        // ══ 出场 ══
        if (targetCount == 0) {
            for (Position pos : holdings)
                orders.add(new Order.Exit(pos.code(), ExitReason.MANUAL, "熊市空仓"));
        } else {
            // 确认期满仓
            for (Position pos : holdings) {
                if (tp.confirmDays() > 0 && pos.holdingDays(date) >= tp.confirmDays()
                        && pos.addCount() == 0) {
                    var score = findScore(pos.code(), todayRanked);
                    if (score.isPresent() && score.get().momentumScore() >= tp.entryGate()) {
                        orders.add(new Order.Adjust(pos.code(), AdjustType.ADD, 1.0,
                            String.format("确认期满仓 %d天", pos.holdingDays(date))));
                    }
                }
            }

            // 去弱留强：砍掉动量最低的
            if (tp.weakCutCount() > 0) {
                var mature = new ArrayList<Position>();
                for (var pos : holdings) {
                    if (exitedCodes(orders).contains(pos.code())) continue;
                    if (tp.minHolding() > 0 && pos.holdingDays(date) < tp.minHolding()) continue;
                    if (tp.confirmDays() > 0 && pos.holdingDays(date) < tp.confirmDays()) continue;
                    mature.add(pos);
                }
                if (mature.size() > tp.holdCount() / 2) {
                    mature.sort((a, b) -> Double.compare(
                        findScore(a.code(), todayRanked).map(s -> s.momentumScore()).orElse(0.0),
                        findScore(b.code(), todayRanked).map(s -> s.momentumScore()).orElse(0.0)));
                    int cut = Math.min(tp.weakCutCount(), mature.size());
                    for (int i = 0; i < cut; i++) {
                        var s = findScore(mature.get(i).code(), todayRanked);
                        if (s.isPresent() && s.get().momentumScore() < tp.signalFloor()) {
                            orders.add(new Order.Exit(mature.get(i).code(), ExitReason.SIGNAL_REVERSAL,
                                String.format("去弱留强 %.0f", s.get().momentumScore())));
                        }
                    }
                }
            }

            // 通过 ExitRule 列表评估出场
            for (Position pos : holdings) {
                if (exitedCodes(orders).contains(pos.code())) continue;
                if (tp.minHolding() > 0 && pos.holdingDays(date) < tp.minHolding()) continue;
                var score = findScore(pos.code(), todayRanked);
                for (var rule : exitRules) {
                    var exit = rule.check(pos, score, snapshot, date);
                    if (exit.isPresent()) { orders.add(exit.get()); break; }
                }
                // 趋势衰减（动量特有，依赖 entryMomentum 状态）
                if (!exitedCodes(orders).contains(pos.code()) && score.isPresent()) {
                    double entry = entryMomentum.getOrDefault(pos.code(), 0.0);
                    if (entry > 0 && entry - score.get().momentumScore() > 25) {
                        orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                            String.format("趋势衰减 入场%.0f→当前%.0f", entry, score.get().momentumScore())));
                    }
                }
            }
        }

        var exited = exitedCodes(orders);

        // ══ 入场 ══
        int slots = targetCount - (int) holdings.stream().filter(p -> !exited.contains(p.code())).count();
        for (StockScore s : todayRanked) {
            if (slots <= 0) break;
            if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
            if (targetCount > 0 && industryRatio(s.industry(), heldCodes, todayRanked) >= 0.40) continue;
            if (s.momentumScore() >= tp.entryGate()) {
                double price = snapshot.price(s.code());
                if (price <= 0) continue;
                double intendedCash = sizer.size(s, snapshot, availableCash, nav(holdings, availableCash), holdings.size());
                orders.add(new Order.Enter(s.code(), s.name(), intendedCash, price,
                    String.format("动量%.0f", s.momentumScore()), (int)s.momentumScore()));
                entryMomentum.put(s.code(), s.momentumScore());
                heldCodes.add(s.code());
                slots--;
            }
        }
        return orders;
    }

    private static double nav(List<Position> holdings, double cash) {
        double mv = holdings.stream().mapToDouble(Position::marketValue).sum();
        return cash + mv;
    }

    private static double industryRatio(String industry, Set<String> heldCodes, List<StockScore> ranked) {
        if (industry == null || industry.isEmpty() || heldCodes.isEmpty()) return 0;
        long same = heldCodes.stream().filter(c ->
            ranked.stream().anyMatch(s -> s.code().equals(c) && industry.equals(s.industry()))).count();
        return (double) same / Math.max(1, heldCodes.size());
    }

    private static Optional<StockScore> findScore(String code, List<StockScore> ranked) {
        return ranked.stream().filter(s -> s.code().equals(code)).findFirst();
    }

    private static Set<String> exitedCodes(List<Order> orders) {
        var s = new HashSet<String>();
        for (Order o : orders) if (o instanceof Order.Exit x) s.add(x.code());
        return s;
    }

    private static Set<String> holdingCodes(List<Position> holdings) {
        var s = new HashSet<String>();
        holdings.forEach(p -> s.add(p.code()));
        return s;
    }
}
