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
 * 价值型策略 — 择时控仓 + 越跌越买 + 止盈锁利。
 *
 * <p>参数由 {@link TradeParams} + {@link TimingPolicy}(CONTRARIAN) 注入。
 *
 * <pre>
 * 入场: valueScore ≥ entryValueMin AND fundamentalScore ≥ entryFundMin (双门控)
 * 出场: 止盈 takeProfit / 基本面评分散落 scoreFloor
 * 加仓: 浮亏 addDrawdown 但价值评分仍 ≥ addScoreMin → 加仓 addRatio
 * 仓位: TimingPolicy.targetCount (CONTRARIAN: 指数回撤越深→越多)
 * </pre>
 */
public final class ValueStrategy implements TradingStrategy {

    private final TradeParams tp;
    private final TimingPolicy timing;

    // 估值便宜度闸口: 价值型必须"够便宜"才入场
    private static final double VALUATION_FLOOR = 55;
    // 估值过高闸口: 持仓估值分过低(泡沫化)即离场
    private static final double OVERVALUATION_EXIT = 25;
    // 越跌越买累计上限（防止无限次加仓导致的仓位膨胀）
    private static final int MAX_ADD_COUNT = 3;

    /** 全参数构造。 */
    public ValueStrategy(TradeParams tradeParams, TimingPolicy timingPolicy) {
        this.tp = tradeParams;
        this.timing = timingPolicy;
    }

    /** 无参构造(= 现状行为, 回归保护)。 */
    public ValueStrategy() {
        this(StrategyParams.value().trade(), StrategyParams.value().timing());
    }

    @Override
    public StrategyDef definition() { return StrategyDef.VALUE; }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash,
                                 List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();
        var heldCodes = holdingCodes(holdings);

        int targetCount = timing.targetCount(snapshot.timingScore(), snapshot.benchmarkDrawdown60d());

        // ══ 择时空仓 → 全卖 ══
        if (targetCount == 0) {
            for (Position pos : holdings) {
                orders.add(new Order.Exit(pos.code(), ExitReason.MANUAL,
                    String.format("择时空仓 评分%.0f", snapshot.timingScore())));
            }
        } else {
            // 1. 出场
            for (Position pos : holdings) {
                if (pos.returnPct() >= tp.takeProfit()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.TAKE_PROFIT,
                        String.format("止盈 +%.0f%%", pos.returnPct() * 100)));
                    continue;
                }
                var score = findScore(pos.code(), todayRanked);
                if (score.isEmpty()) continue;
                // 估值过高(泡沫化)→离场
                if (score.get().valuationScore() < OVERVALUATION_EXIT) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        "估值过高: " + Math.round(score.get().valuationScore())));
                    continue;
                }
                if (score.get().fundamentalScore() < tp.scoreFloor()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        "基本面恶化: " + Math.round(score.get().fundamentalScore())));
                }
            }

            var exited = exitedCodes(orders);

            // 2. 加仓: 浮亏但评分高 → 越跌越买
            for (Position pos : holdings) {
                if (exited.contains(pos.code())) continue;
                if (pos.returnPct() <= tp.addDrawdown() && pos.addCount() < MAX_ADD_COUNT) {
                    var score = findScore(pos.code(), todayRanked);
                    if (score.isPresent() && score.get().valueScore() >= tp.addScoreMin()) {
                        orders.add(new Order.Adjust(pos.code(), AdjustType.ADD, tp.addRatio(),
                            String.format("越跌越买 浮亏%.0f%% 评分%.0f",
                                pos.returnPct() * 100, score.get().valueScore())));
                    }
                }
            }

            // 3. 入场
            int slots = targetCount - holdings.size() + exited.size();
            for (StockScore s : todayRanked) {
                if (slots <= 0) break;
                if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
                if (s.valueScore() >= tp.entryValueMin() && s.fundamentalScore() >= tp.entryFundMin()
                        && s.valuationScore() >= VALUATION_FLOOR) {
                    double price = snapshot.price(s.code());
                    if (price <= 0) continue;
                    orders.add(new Order.Enter(s.code(), s.name(), EntryMode.SCALING, 0, price,
                        String.format("价值%.0f 择时%.0f", s.valueScore(), snapshot.timingScore())));
                    heldCodes.add(s.code());
                    slots--;
                }
            }
        }

        return orders;
    }

    // ═══════════════════════════════════════════════════════════════
    // 辅助
    // ═══════════════════════════════════════════════════════════════

    private static Optional<StockScore> findScore(String code, List<StockScore> ranked) {
        return ranked.stream().filter(s -> s.code().equals(code)).findFirst();
    }

    private static Set<String> holdingCodes(List<Position> holdings) {
        var s = new HashSet<String>();
        holdings.forEach(p -> s.add(p.code()));
        return s;
    }

    private static Set<String> exitedCodes(List<Order> orders) {
        var s = new HashSet<String>();
        for (Order o : orders) {
            if (o instanceof Order.Exit x) s.add(x.code());
        }
        return s;
    }
}
