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
 * 入场: 动量分 > entryGate → 按排名买入
 * 出场:
 *   1. 止损: 从买入价跌超 stopLoss
 *   2. 止盈: 收益超 takeProfit (保护利润)
 *   3. 信号反转: 动量分跌破 signalFloor (趋势彻底破了)
 *   4. 排名坠落: 跌出排名前 rankFloor
 *   5. 择时空仓: 指数择时 = floor
 *
 * 仓位: TimingPolicy.targetCount (DIRECTIONAL)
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

        // 目标持仓数: 旧校准器用 setThresholds 覆盖时走旧式; 新代码走 TimingPolicy
        int targetCount = _legacyTiming
            ? timingTargetCount(snapshot.timingScore())
            : timing.targetCount(snapshot.timingScore(), snapshot.benchmarkDrawdown60d());

        // ══ 出场 ══
        if (targetCount == 0) {
            // 择时空仓 → 全部清仓
            for (Position pos : holdings) {
                orders.add(new Order.Exit(pos.code(), ExitReason.MANUAL,
                    String.format("择时空仓 评分%.0f", snapshot.timingScore())));
            }
        } else {
            for (Position pos : holdings) {
                // 最短持有期: 未满5天不评估出场,降低噪音交易
                if (tp.minHolding() > 0 && pos.holdingDays(date) < tp.minHolding()) {
                    continue;
                }
                double ret = pos.returnPct();
                int rank = findRank(pos.code(), todayRanked);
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
                // 4. 排名坠落
                else if (rank > tp.rankFloor()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.RANK_DECLINE,
                        "排名坠落 " + rank));
                }
                // 5. 趋势衰减: 动量比入场时下降>30 → 趋势破了
                else if (score.isPresent()) {
                    double entry = entryMomentum.getOrDefault(pos.code(), 0.0);
                    if (entry > 0 && entry - score.get().momentumScore() > 30) {
                        orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                            String.format("趋势衰减 入场%.0f→当前%.0f", entry, score.get().momentumScore())));
                    }
                }
            }
        }

        var exited = new HashSet<String>();
        orders.stream().filter(o -> o instanceof Order.Exit)
            .forEach(o -> exited.add(((Order.Exit) o).code()));

        // ══ 入场 ══
        int slots = targetCount - (holdings.size() - exited.size());
        for (StockScore s : todayRanked) {
            if (slots <= 0) break;
            if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
            if (shouldEnter(s, snapshot, orders)) {
                slots--;
            }
        }

        // 去弱留强: 满仓时用更强候选替换最弱持仓
        if (slots <= 0 && !holdings.isEmpty()) {
            var weakest = holdings.stream()
                .filter(p -> !exited.contains(p.code()))
                .min((a, b) -> Double.compare(
                    findScore(a.code(), todayRanked).map(StockScore::momentumScore).orElse(0.0),
                    findScore(b.code(), todayRanked).map(StockScore::momentumScore).orElse(0.0)));
            if (weakest.isPresent()) {
                double weakScore = findScore(weakest.get().code(), todayRanked)
                    .map(StockScore::momentumScore).orElse(0.0);
                for (StockScore s : todayRanked) {
                    if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
                    double adjustedScore = s.momentumScore() + getSectorBoost(s.code(), snapshot);
                    if (adjustedScore < tp.entryGate() || s.momentumScore() > 85) continue;
                    // 候选比最弱持仓强10分以上 → 去弱留强
                    if (adjustedScore - weakScore > 10) {
                        orders.add(new Order.Exit(weakest.get().code(), ExitReason.RANK_DECLINE,
                            String.format("去弱留强 %.0f→%.0f", weakScore, s.momentumScore())));
                        exited.add(weakest.get().code());
                        if (shouldEnter(s, snapshot, orders)) break;
                    }
                }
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

    private static Set<String> holdingCodes(List<Position> holdings) {
        var s = new HashSet<String>();
        holdings.forEach(p -> s.add(p.code()));
        return s;
    }
}
