package com.jujin.agent.analysis.trade;

import com.jujin.agent.analysis.BatchScoreEngine.StockScore;
import com.jujin.agent.analysis.MarketSnapshot;
import com.jujin.agent.analysis.Position;
import com.jujin.agent.analysis.StrategyDef;
import com.jujin.agent.analysis.KellyCalibrationService;
import com.jujin.agent.analysis.KellyCalibrationService.KellyTable;
import com.jujin.agent.analysis.KellyCalibrationService.BucketEntry;

import java.time.LocalDate;
import java.util.*;

/**
 * 动量型策略 — 趋势在哪就持有多久，没有固定持仓期限。
 *
 * <pre>
 * 入场: 动量分 > 50 → 按排名买入 Top N
 * 出场 (任意一条触发):
 *   1. 止损: 从买入价跌超 10%
 *   2. 止盈: 收益超 25% (保护利润)
 *   3. 信号反转: 动量分跌破 30 (趋势彻底破了)
 *   4. 排名坠落: 跌出排名前 200（之前是市场最强，现在不是了）
 *   5. 择时空仓: 市场择时分=0
 *
 * 仓位: 择时分动态控制
 *   ≥75 → 5只 | ≥60 → 3只 | ≥45 → 1只 | <45 → 0只
 * </pre>
 */
public final class MomentumStrategy implements TradingStrategy {

    private static final int TOP_N = 5;
    private static final double STOP_LOSS = -0.10;    // 硬止损
    private static final double TAKE_PROFIT = 0.25;    // 止盈保护
    private static final double SIGNAL_FLOOR = 30;     // 动量分散跌破此值 = 反转
    private static final int RANK_FLOOR = 200;          // 跌出前200 = 不强了

    // 择时阈值 (volatile for calibration override)
    private volatile int threshold5 = 75, threshold3 = 60, threshold1 = 45;

    // 凯利校准表 (惰性加载)
    private static volatile KellyTable kellyTable;

    public MomentumStrategy(int threshold5, int threshold3, int threshold1) {
        this.threshold5 = threshold5;
        this.threshold3 = threshold3;
        this.threshold1 = threshold1;
    }

    public MomentumStrategy() { this(75, 60, 45); }

    /** 校准期间动态调整阈值。 */
    public void setThresholds(int t5, int t3, int t1) {
        this.threshold5 = t5; this.threshold3 = t3; this.threshold1 = t1;
    }

    @Override
    public StrategyDef definition() { return StrategyDef.MOMENTUM; }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash,
                                 List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();
        var heldCodes = holdingCodes(holdings);
        int targetCount = timingTargetCount(snapshot.timingScore());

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

                // 1. 硬止损 (不变)
                if (ret <= STOP_LOSS) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.STOP_LOSS,
                        String.format("止损 %.0f%%", ret * 100)));
                }
                // 2. 止盈 (新增)
                else if (ret >= TAKE_PROFIT) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.TAKE_PROFIT,
                        String.format("止盈 +%.0f%%", ret * 100)));
                }
                // 3. 信号反转：动量分跌破底线 (新增)
                else if (score.isPresent() && score.get().momentumScore() < SIGNAL_FLOOR) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        String.format("动量信号反转 %.0f", score.get().momentumScore())));
                }
                // 4. 排名坠落 (放宽到200)
                else if (rank > RANK_FLOOR) {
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
            // 行业轮动补正后检查（先算 adjustedScore，再决定是否突破门控）
            double sectorBoost = getSectorBoost(s.code(), snapshot);
            double adjustedScore = s.momentumScore() + sectorBoost;
            if (adjustedScore < 50) continue;  // 得分不足，试下一个
            double price = snapshot.price(s.code());
            if (price <= 0) continue;

            // 凯利过滤: 分数段无正期望 → 不进场
            double kelly = getKellyFraction(s.momentumScore());
            if (kelly < 0.05) continue;  // 跳过，不消耗slot

            // 凯利仓位权重: 分数越高→仓位越大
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

    /**
     * 从凯利校准表查某个动量分段的凯利仓位比例。
     * 使用 20 天持有周期（动量典型持仓）。
     */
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

        var stats = kellyTable.tables().get(20); // 20 天持有
        if (stats == null) return 0.10;

        int bucket = ((int) score / 10) * 10;
        var entry = stats.buckets().get(bucket);
        return entry != null ? entry.kelly() : 0.10;
    }

    private int timingTargetCount(double timingScore) {
        if (timingScore >= threshold5) return 5;
        if (timingScore >= threshold3) return 3;
        if (timingScore >= threshold1) return 1;
        return 0;
    }

    private static int findRank(String code, List<StockScore> ranked) {
        for (int i = 0; i < ranked.size(); i++) {
            if (ranked.get(i).code().equals(code)) return i;
        }
        return Integer.MAX_VALUE;
    }

    private static Optional<StockScore> findScore(String code, List<StockScore> ranked) {
        return ranked.stream().filter(s -> s.code().equals(code)).findFirst();
    }

    /** 行业轮动: 股票所在板块的平均热度 → 动量补正 [-3, +5]。 */
    private static double getSectorBoost(String code, MarketSnapshot snapshot) {
        var heat = snapshot.sectorHeat();
        if (heat == null || heat.isEmpty()) return 0;
        // 简单: 取板块热度的中位数作为市场基调，对高动量股加权
        double sum = 0; int count = 0;
        for (double v : heat.values()) { sum += v; count++; }
        if (count == 0) return 0;
        double avg = sum / count;
        // 平均热度 × 50 → [-3, +5] 范围
        return Math.max(-3, Math.min(5, avg * 50));
    }

    private static Set<String> holdingCodes(List<Position> holdings) {
        var s = new HashSet<String>();
        holdings.forEach(p -> s.add(p.code()));
        return s;
    }
}
