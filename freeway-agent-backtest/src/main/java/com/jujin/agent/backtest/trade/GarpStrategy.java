package com.jujin.agent.backtest.trade;

import com.jujin.agent.backtest.MarketSnapshot;
import com.jujin.agent.backtest.Position;
import com.jujin.agent.backtest.StrategyParams;
import com.jujin.agent.backtest.StrategyParams.TradeParams;
import com.jujin.agent.backtest.StrategyParams.TimingPolicy;
import com.jujin.agent.strategy.StockScore;
import com.jujin.agent.strategy.StrategyDef;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.TradingCalendar;

import java.time.LocalDate;
import java.util.*;

/**
 * GARP 型策略 — 成长+估值+择时控仓。
 *
 * <p>参数由 {@link TradeParams} + {@link TimingPolicy}(NEUTRAL) 注入。
 *
 * <pre>
 * 持仓: TimingPolicy.targetCount (NEUTRAL: 保底仓1只, 永不空仓)
 * 周期: minHolding - maxHolding 天
 * 出场: 止盈 takeProfit / 持仓 > maxHolding 时间止损 / garpScore < scoreFloor
 * 换股: 每 reviewInterval 天审视, 评分差 > replaceDelta 才换
 * 因子: garpScore >= entryGate
 * </pre>
 */
public final class GarpStrategy implements TradingStrategy {

    private final TradeParams tp;
    private final TimingPolicy timing;

    /** 全参数构造。 */
    public GarpStrategy(TradeParams tradeParams, TimingPolicy timingPolicy) {
        this.tp = tradeParams;
        this.timing = timingPolicy;
    }

    /** 无参构造(= 现状行为, 回归保护)。 */
    public GarpStrategy() {
        this(StrategyParams.garp().trade(), StrategyParams.garp().timing());
    }

    @Override
    public StrategyDef definition() { return StrategyDef.GARP; }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash,
                                 List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();
        var heldCodes = holdingCodes(holdings);

        int targetCount = timing.targetCount(snapshot.timingScore(), snapshot.benchmarkDrawdown60d());

        // ══ 出场 ══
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

        for (Position pos : holdings) {
            if (orders.stream().anyMatch(o -> o instanceof Order.Exit e && e.code().equals(pos.code())))
                continue;
            int calendarDays = pos.holdingDays(date);
            int tradeDays = countTradingDays(pos.entryDate(), date);

            if (pos.returnPct() >= tp.takeProfit()) {
                orders.add(new Order.Exit(pos.code(), ExitReason.TAKE_PROFIT,
                    String.format("止盈 +%.0f%%", pos.returnPct() * 100)));
                continue;
            }
            if (calendarDays >= tp.maxHolding()) {
                orders.add(new Order.Exit(pos.code(), ExitReason.TIME_STOP,
                    "持仓到期 " + calendarDays + "天"));
                continue;
            }
            var score = findScore(pos.code(), todayRanked);
            if (score.isPresent() && score.get().garpScore() < tp.scoreFloor()) {
                orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                    "GARP评分跌破 " + tp.scoreFloor()));
                continue;
            }
            // 艾古路线图: 出货/混沌期 → 强制离场
            if (score.isPresent() && score.get().roadmapStage() < 10) {
                orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                    "路线图出货期 阶段" + Math.round(score.get().roadmapStage())));
                continue;
            }
            if (tradeDays >= tp.minHolding() && tradeDays % tp.reviewInterval() == 0) {
                var better = findReplacement(pos, todayRanked, heldCodes);
                if (better.isPresent()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.RANK_DECLINE,
                        "月度升级: " + better.get().code()));
                    orders.add(new Order.Enter(better.get().code(), better.get().name(),
                        EntryMode.FULL, 0, snapshot.price(better.get().code()),
                        "GARP升级 " + Math.round(better.get().garpScore())));
                    heldCodes.remove(pos.code());
                    heldCodes.add(better.get().code());
                }
            }
        }

        var exited = new HashSet<String>();
        orders.stream().filter(o -> o instanceof Order.Exit)
            .forEach(o -> exited.add(((Order.Exit) o).code()));

        // ══ 入场 ══ — 持仓上限取 holdCount 和 TimingPolicy 的较小值
        int maxHold = Math.min(tp.holdCount(), targetCount);
        int activeCount = holdings.size() - exited.size();
        int slots = maxHold - activeCount;
        for (StockScore s : todayRanked) {
            if (slots <= 0) break;
            if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
            if (s.garpScore() < tp.entryGate()) break;
            if (s.valuationScore() <= 0) continue;  // 排除未盈利/估值为零的股票
            if (maxHold > 0 && industryRatio(s.industry(), heldCodes, todayRanked) >= 0.40) continue;
            double price = snapshot.price(s.code());
            if (price <= 0) continue;
            orders.add(new Order.Enter(s.code(), s.name(), EntryMode.FULL, 0, price,
                String.format("GARP%.0f", s.garpScore())));
            slots--;
        }

        return orders;
    }

    private Optional<StockScore> findReplacement(Position pos, List<StockScore> ranked,
                                                  Set<String> held) {
        var cur = findScore(pos.code(), ranked);
        if (cur.isEmpty()) return Optional.empty();
        double curScore = cur.get().garpScore();
        for (StockScore s : ranked) {
            if (held.contains(s.code())) continue;
            if (s.garpScore() - curScore > tp.replaceDelta()) return Optional.of(s);
        }
        return Optional.empty();
    }

    private static Optional<StockScore> findScore(String code, List<StockScore> ranked) {
        return ranked.stream().filter(s -> s.code().equals(code)).findFirst();
    }

    private static Set<String> holdingCodes(List<Position> holdings) {
        var s = new HashSet<String>();
        holdings.forEach(p -> s.add(p.code()));
        return s;
    }

    /** 行业集中度: heldCodes 中同行业占比 ≥ 40% 则拒绝新入场。 */
    private static double industryRatio(String industry, Set<String> heldCodes,
                                         List<StockScore> ranked) {
        if (industry == null || industry.isEmpty() || heldCodes.isEmpty()) return 0;
        long same = heldCodes.stream().filter(c ->
            ranked.stream().anyMatch(s -> s.code().equals(c) && industry.equals(s.industry()))
        ).count();
        return (double) same / Math.max(1, heldCodes.size());
    }

    private static int countTradingDays(LocalDate from, LocalDate to) {
        int count = 0;
        LocalDate d = from;
        while (!d.isAfter(to)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) count++;
            d = d.plusDays(1);
        }
        return count;
    }
}
