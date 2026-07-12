package com.jujin.agent.backtest.trade;

import com.jujin.agent.backtest.KellyCalibrationService;
import com.jujin.agent.backtest.KellyCalibrationService.KellyTable;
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

    // 凯利校准表 (惰性加载)
    private static volatile KellyTable kellyTable;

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

            // 板块热度补正
            double sectorBoost = getSectorBoost(s.code(), snapshot);
            double adjustedScore = s.momentumScore() + sectorBoost;
            if (adjustedScore < tp.entryGate()) continue;
            double price = snapshot.price(s.code());
            if (price <= 0) continue;

            // 凯利过滤
            double kelly = getKellyFraction(s.momentumScore());
            if (kelly < tp.kellyFilter()) continue;

            // 凯利仓位权重
            double size = Math.min(1.0, kelly * 3.0);
            EntryMode mode = size > 0.8 ? EntryMode.FULL
                : size > 0.5 ? EntryMode.HALF : EntryMode.QUARTER;

            orders.add(new Order.Enter(s.code(), s.name(), mode, 0, price,
                String.format("动量%.0f kelly=%.0f%% 择时%.0f",
                    s.momentumScore(), kelly * 100, snapshot.timingScore())));
            slots--;
        }

        return orders;
    }

    /** 凯利仓位。 */
    private static double getKellyFraction(double score) {
        if (kellyTable == null) {
            try {
                var f = java.nio.file.Path.of(
                    System.getProperty("user.home"), ".freeway-agent",
                    "diagnosis/calibration/kelly.json");
                if (java.nio.file.Files.exists(f)) {
                    var json = java.nio.file.Files.readString(f);
                    kellyTable = KellyCalibrationService.parseKellyTable(json);
                }
            } catch (Exception e) { return 0.10; }
        }
        if (kellyTable == null) return 0.10;
        var stats = kellyTable.tables().get(20);
        if (stats == null) return 0.10;
        int bucket = ((int) score / 10) * 10;
        var entry = stats.buckets().get(bucket);
        return entry != null ? entry.kelly() : 0.10;
    }

    /** 行业轮动: 板块平均热度 → 动量补正 [sectorBoostMin, sectorBoostMax]。 */
    private double getSectorBoost(String code, MarketSnapshot snapshot) {
        var heat = snapshot.sectorHeat();
        if (heat == null || heat.isEmpty()) return 0;
        double sum = 0; int count = 0;
        for (double v : heat.values()) { sum += v; count++; }
        if (count == 0) return 0;
        double avg = sum / count;
        return Math.max(tp.sectorBoostMin(), Math.min(tp.sectorBoostMax(), avg * 50));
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
