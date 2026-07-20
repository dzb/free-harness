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
 * 动量型策略 — 趋势在哪就持有多久，没有固定持仓期限。
 *
 * <p>参数由 {@link TradeParams} + {@link TimingPolicy} 注入，
 * 默认值=现状 hardcode，回归保护。
 *
 * <pre>
 * 入场: 动量分 > entryGate → 按动量分级建仓(85+全仓,70+半仓,其余1/4)
 * 去弱留强: 每周期砍最弱的 weakCutCount 只, 留下的仓位自然增大
 * 出场:
 *   1. 止损: -10%
 *   2. 止盈: +25%
 *   3. 信号反转: 动量跌破 signalFloor(30)
 *   4. 趋势衰减: 动量比入场时下降>15→趋势破了
 *   5. 择时空仓: trendRegime != 2
 * </pre>
 */
public final class MomentumStrategy implements TradingStrategy {

    private final TradeParams tp;
    private final TimingPolicy timing;

    // volatile for calibration backward compat (WeightCalibrator 调用 setThresholds)
    private volatile int _t5 = 75, _t3 = 60, _t1 = 45;

    /** 三参数构造(校准期间用)。退化为旧式 timingTargetCount。 */
    public MomentumStrategy(int threshold5, int threshold3, int threshold1) {
        this.tp = StrategyParams.defaultsFor("momentum").trade();
        this.timing = TimingPolicy.directional();
        this._t5 = threshold5; this._t3 = threshold3; this._t1 = threshold1;
        this._legacyTiming = true;
    }

    /** 全参数构造（新代码推荐）。 */
    public MomentumStrategy(TradeParams tradeParams, TimingPolicy timingPolicy) {
        this.tp = tradeParams;
        this.timing = timingPolicy;
    }

    /** 无参构造(= 现状行为, 回归保护)。 */
    public MomentumStrategy() {
        this(StrategyParams.momentum().trade(), StrategyParams.momentum().timing());
    }

    /** 校准期间动态调整阈值(兼容旧 WeightCalibrator)。退化为旧 timingTargetCount 计算。 */
    public void setThresholds(int t5, int t3, int t1) {
        this._t5 = t5; this._t3 = t3; this._t1 = t1;
        this._legacyTiming = true;
    }

    /** 旧式择时计算(阈值被 setThresholds 覆盖时启用)。 */
    private boolean _legacyTiming = false;
    /** 记录入场时的动量分, 用于趋势衰减出场判断。 */
    private final Map<String, Double> entryMomentum = new HashMap<>();
    private int timingTargetCount(double timingScore) {
        if (timingScore >= _t5) return 5;
        if (timingScore >= _t3) return 3;
        if (timingScore >= _t1) return 1;
        return 0;
    }

    @Override
    public StrategyDef definition() { return StrategyDef.MOMENTUM; }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash,
                                 List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();
        var heldCodes = holdingCodes(holdings);

        // 趋势研判: 200MA牛熊分界。牛市满仓,熊市空仓(避损)
        int targetCount = snapshot.trendRegime() == 2 ? tp.holdCount() : 0;

        // ══ 出场 ══
        if (targetCount == 0) {
            for (Position pos : holdings) {
                orders.add(new Order.Exit(pos.code(), ExitReason.MANUAL,
                    String.format("熊市空仓")));
            }
        } else {
            // 0. 确认期满仓: 首仓买了一半,确认期过后补满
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

            // 去弱留强: 仅针对已过确认期的持仓,砍掉动量分最低的
            if (tp.weakCutCount() > 0) {
                var matureHoldings = new ArrayList<Position>();
                for (Position pos : holdings) {
                    if (exitedCodes(orders).contains(pos.code())) continue;
                    if (tp.minHolding() > 0 && pos.holdingDays(date) < tp.minHolding()) continue;
                    if (tp.confirmDays() > 0 && pos.holdingDays(date) < tp.confirmDays()) continue;
                    matureHoldings.add(pos);
                }
                if (matureHoldings.size() > tp.holdCount() / 2) {
                    matureHoldings.sort((a, b) -> {
                        double sa = findScore(a.code(), todayRanked).map(s -> s.momentumScore()).orElse(0.0);
                        double sb = findScore(b.code(), todayRanked).map(s -> s.momentumScore()).orElse(0.0);
                        return Double.compare(sa, sb);
                    });
                    int cut = Math.min(tp.weakCutCount(), matureHoldings.size());
                    for (int i = 0; i < cut && i < matureHoldings.size(); i++) {
                        var pos = matureHoldings.get(i);
                        var s = findScore(pos.code(), todayRanked);
                        if (s.isPresent() && s.get().momentumScore() < tp.signalFloor()) {
                            orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                                String.format("去弱留强 %.0f", s.get().momentumScore())));
                        }
                    }
                }
            }

            for (Position pos : holdings) {
                if (exitedCodes(orders).contains(pos.code())) continue;
                if (tp.minHolding() > 0 && pos.holdingDays(date) < tp.minHolding()) continue;
                double ret = pos.returnPct();
                var score = findScore(pos.code(), todayRanked);

                // 1. 硬止损
                if (ret <= -tp.stopLoss()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.STOP_LOSS,
                        String.format("止损 %.0f%%", ret * 100)));
                }
                // 2. 止盈
                else if (ret >= tp.takeProfit()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.TAKE_PROFIT,
                        String.format("止盈 +%.0f%%", ret * 100)));
                }
                // 3. 信号反转：动量分跌破 signalFloor
                else if (score.isPresent() && score.get().momentumScore() < tp.signalFloor()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        String.format("动量信号反转 %.0f", score.get().momentumScore())));
                }
                // 4. 趋势衰减: 动量比入场时下降>15 → 趋势破了(不再看排名)
                else if (score.isPresent()) {
                    double entry = entryMomentum.getOrDefault(pos.code(), 0.0);
                    if (entry > 0 && entry - score.get().momentumScore() > 25) {
                        orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                            String.format("趋势衰减 入场%.0f→当前%.0f", entry, score.get().momentumScore())));
                    }
                }
            }
        }

        var exited = new HashSet<String>();
        orders.stream().filter(o -> o instanceof Order.Exit)
            .forEach(o -> exited.add(((Order.Exit) o).code()));

        // ══ 入场: 动量分级建仓(越强仓位越大) ══
        int activeHoldings = holdings.size() - exited.size();
        int slots = targetCount - activeHoldings;
        for (StockScore s : todayRanked) {
            if (slots <= 0) break;
            if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
            if (targetCount > 0 && industryRatio(s.industry(), heldCodes, todayRanked) >= 0.40) continue;
            if (s.momentumScore() >= tp.entryGate()) {
                double price = snapshot.price(s.code());
                if (price <= 0) continue;
                // 动量分级: 80+全仓, 70+半仓, 其余1/4仓(小仓试错)
                EntryMode mode = s.momentumScore() >= 80 ? EntryMode.FULL
                    : s.momentumScore() >= 70 ? EntryMode.HALF
                    : EntryMode.QUARTER;
                orders.add(new Order.Enter(s.code(), s.name(), mode, 0, price,
                    String.format("动量%.0f", s.momentumScore())));
                entryMomentum.put(s.code(), s.momentumScore());
                heldCodes.add(s.code());
                slots--;
            }
        }

        return orders;
    }

    /** 入场封装: check price + create order + record momentum。 */
    private boolean shouldEnter(StockScore s, MarketSnapshot snapshot, List<Order> orders) {
        double adjustedScore = s.momentumScore() + getSectorBoost(s.code(), snapshot);
        if (adjustedScore < tp.entryGate()) return false;
        if (s.momentumScore() > 85) return false;
        double price = snapshot.price(s.code());
        if (price <= 0) return false;
        // 连续仓位: 信号越强仓位越大 (80+全仓, 65+半仓, 其余1/4仓)
        EntryMode mode = adjustedScore >= 80 ? EntryMode.FULL
            : adjustedScore >= 65 ? EntryMode.HALF : EntryMode.QUARTER;
        orders.add(new Order.Enter(s.code(), s.name(), mode, 0, price,
            String.format("动量%.0f 择时%.0f", s.momentumScore(), snapshot.timingScore())));
        entryMomentum.put(s.code(), s.momentumScore());
        return true;
    }

    /** 行业集中度。 */
    private static double industryRatio(String industry, Set<String> heldCodes,
                                         List<StockScore> ranked) {
        if (industry == null || industry.isEmpty() || heldCodes.isEmpty()) return 0;
        long same = heldCodes.stream().filter(c ->
            ranked.stream().anyMatch(s -> s.code().equals(c) && industry.equals(s.industry()))
        ).count();
        return (double) same / Math.max(1, heldCodes.size());
    }

    /** 个股所属板块热度 → 动量补正 [sectorBoostMin, sectorBoostMax]。 */
    private double getSectorBoost(String code, MarketSnapshot snapshot) {
        double stockHeat = snapshot.sectorHeatFor(code);
        return Math.max(tp.sectorBoostMin(), Math.min(tp.sectorBoostMax(), stockHeat * 50));
    }

    // ═══════════════════════════════════════════════════════════════
    // 辅助
    // ═══════════════════════════════════════════════════════════════

    private static int findRank(String code, List<StockScore> ranked) {
        for (int i = 0; i < ranked.size(); i++) {
            if (ranked.get(i).code().equals(code)) return i;
        }
        return Integer.MAX_VALUE;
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
