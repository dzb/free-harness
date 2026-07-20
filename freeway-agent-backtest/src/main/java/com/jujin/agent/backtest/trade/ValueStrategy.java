package com.jujin.agent.backtest.trade;

import com.jujin.agent.backtest.MarketSnapshot;
import com.jujin.agent.backtest.Position;
import com.jujin.agent.backtest.StrategyParams;
import com.jujin.agent.backtest.StrategyParams.TradeParams;
import com.jujin.agent.backtest.StrategyParams.TimingPolicy;
import com.jujin.agent.data.SectorRSService;
import com.jujin.agent.strategy.StockScore;
import com.jujin.agent.strategy.StrategyDef;

import java.time.LocalDate;
import java.util.*;

/**
 * 价值型策略 — 板块RS加速度择时 + 三档浮亏加仓。
 *
 * <p>核心改动（相对原版）：
 * <ul>
 *   <li><b>Sector RS 加速度择时</b>：板块仍冷（accel < 阈值）→ {@link EntryMode#QUARTER} 底仓监测；
 *       板块转暖（accel ≥ 阈值）→ {@link EntryMode#SCALING} 正常建仓。</li>
 *   <li><b>三档浮亏加仓</b>：以底仓为基准，浮亏 >10%/20%/30% 分别买入底仓的 2×/3×/5×，
 *       打完完成进场。替换原 addDrawdown/addScoreMin/addRatio 单档越跌越买。</li>
 *   <li><b>无止损</b>：保留止盈(+50%) / 基本面恶化 / 估值泡沫出场，无硬止损。</li>
 * </ul>
 *
 * <p>参数由 {@link TradeParams} + {@link TimingPolicy} 注入。
 * 可选传入 {@link SectorRSService}（null = 退化到 SCALING 模式，即原版行为）。
 */
public final class ValueStrategy implements TradingStrategy {

    private final TradeParams tp;
    private final TimingPolicy timing;
    private final SectorRSService sectorRSService;
    private final boolean monitoringEnabled;

    // 估值便宜度闸口
    private static final double VALUATION_FLOOR = 55;
    // 估值过高(泡沫化)即离场
    private static final double OVERVALUATION_EXIT = 25;
    // 三档加仓上限（正好 3 档）
    private static final int MAX_ADD_COUNT = 3;
    // Sector RS 加速度阈值: < 此值 → QUARTER 底仓, ≥ → SCALING 正常建仓
    private static final double SECTOR_ACCEL_THRESHOLD = 45;

    // 三档浮亏触发阈值 [10%, 20%, 30%]
    private static final double[] DRAWDOWN_TIERS = {-0.10, -0.20, -0.30};
    // 每档相对底仓的倍数 [2×, 3×, 5×]
    private static final double[] DRAWDOWN_MULTIPLIERS = {2.0, 3.0, 5.0};

    /** 全参数构造（SectorRSService 传入则启用监测模式）。 */
    public ValueStrategy(TradeParams tradeParams, TimingPolicy timingPolicy,
                         SectorRSService sectorRSService) {
        this.tp = tradeParams;
        this.timing = timingPolicy;
        this.sectorRSService = sectorRSService;
        this.monitoringEnabled = sectorRSService != null;
    }

    /** 无 SectorRSService 构造（退化到 SCALING 模式，保留原版行为）。 */
    public ValueStrategy(TradeParams tradeParams, TimingPolicy timingPolicy) {
        this(tradeParams, timingPolicy, null);
    }

    /** 无参构造(= 默认参数，退化行为)。 */
    public ValueStrategy() {
        this(StrategyParams.value().trade(), StrategyParams.value().timing(), null);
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
                if (score.get().valuationScore() < OVERVALUATION_EXIT) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        "估值过高: " + Math.round(score.get().valuationScore())));
                    continue;
                }
                // 基本面恶化: scoreFloor(40) + 绝对底线(25) + 连续恶化
                double fs = score.get().fundamentalScore();
                if (fs < tp.scoreFloor()) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        String.format("基本面恶化 %.0f<%.0f", fs, tp.scoreFloor())));
                } else if (fs < 25) {
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        String.format("基本面崩溃 %.0f", fs)));
                } else if (pos.returnPct() < -0.20 && pos.holdingDays(date) > 90) {
                    // 持有>90天 亏损>20% → 价值陷阱确认(无论基本面)
                    orders.add(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                        String.format("价值陷阱 亏损%.0f%% %d天", pos.returnPct()*100, pos.holdingDays(date))));
                }
            }

            var exited = exitedCodes(orders);

            // 2. 三档浮亏加仓（替换原越跌越买）
            for (Position pos : holdings) {
                if (exited.contains(pos.code())) continue;
                if (pos.addCount() >= MAX_ADD_COUNT) continue; // 三档打完

                int tier = pos.addCount(); // 0=第1档, 1=第2档, 2=第3档
                double trigger = DRAWDOWN_TIERS[tier];

                if (pos.returnPct() <= trigger) {
                    var score = findScore(pos.code(), todayRanked);
                    if (score.isPresent() && score.get().valueScore() >= tp.addScoreMin()) {
                        // 底仓投资额 = 初始底仓股数 × 底仓入场均价
                        double monitoringInvestment = pos.initialShares() * pos.monitoringCost();
                        double multiplier = DRAWDOWN_MULTIPLIERS[tier];
                        double targetAdd = monitoringInvestment * multiplier;

                        // deltaRatio = 应加投资额 / 当前持仓市值
                        double currentMV = pos.marketValue();
                        double deltaRatio = currentMV > 0 ? targetAdd / currentMV : 1.0;
                        // 上限保护: 单次加仓不超过持仓市值的 10 倍（防止极端大额触发）
                        deltaRatio = Math.min(deltaRatio, 10.0);

                        orders.add(new Order.Adjust(pos.code(), AdjustType.ADD, deltaRatio,
                            String.format("三档加仓[%d/3] 浮亏%.0f%% 底仓%.0f股×%.1f倍 目标+%.0f",
                                tier + 1, pos.returnPct() * 100,
                                pos.initialShares(), multiplier, targetAdd)));
                    }
                }
            }

            // 3. 入场 — 持仓上限取 holdCount 和 TimingPolicy 的较小值
            int maxHold = Math.min(tp.holdCount(), targetCount);
            int activeCount = (int) holdings.stream().filter(p -> !exited.contains(p.code())).count();
            int slots = maxHold - activeCount;
            for (StockScore s : todayRanked) {
                if (slots <= 0) break;
                if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
                if (s.valueScore() >= tp.entryValueMin() && s.fundamentalScore() >= tp.entryFundMin()
                        && s.valuationScore() >= VALUATION_FLOOR) {
                    double price = snapshot.price(s.code());
                    if (price <= 0) continue;

                    EntryMode entryMode;
                    String entryReason;
                    if (monitoringEnabled) {
                        double rsAccel = sectorRSService.getStockRSAccel(s.code(), date);
                        if (rsAccel >= SECTOR_ACCEL_THRESHOLD) {
                            entryMode = EntryMode.SCALING;
                            entryReason = String.format("价值%.0f RS加速%.0f→正常",
                                s.valueScore(), rsAccel);
                        } else {
                            entryMode = EntryMode.QUARTER;
                            entryReason = String.format("价值%.0f RS加速%.0f→底仓",
                                s.valueScore(), rsAccel);
                        }
                    } else {
                        entryMode = EntryMode.SCALING;
                        entryReason = String.format("价值%.0f 择时%.0f",
                            s.valueScore(), snapshot.timingScore());
                    }

                    orders.add(new Order.Enter(s.code(), s.name(), entryMode, 0, price, entryReason));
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
