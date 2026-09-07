package com.jujin.harness.strategy.aigu;

import com.jujin.harness.backtest.MarketSnapshot;
import com.jujin.harness.backtest.PortfolioManager;
import com.jujin.harness.backtest.Position;
import com.jujin.harness.backtest.trade.AdjustType;
import com.jujin.harness.backtest.trade.ExitReason;
import com.jujin.harness.backtest.trade.Order;
import com.jujin.harness.data.KLineBar;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.db.KlineStore;
import com.jujin.harness.data.indicator.AiguSignalDetector;
import com.jujin.harness.data.indicator.AiguSignalDetector.Signals;
import com.jujin.harness.strategy.GateService;
import com.jujin.harness.strategy.StockFactors;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.StrategyDef;
import com.jujin.harness.strategy.runtime.ExitRule;
import com.jujin.harness.strategy.runtime.TimingPolicy;
import com.jujin.harness.strategy.runtime.TradingStrategy;
import java.time.LocalDate;
import java.util.*;

/**
 * 艾古策略 — 形态事件驱动(区别于因子打分)。
 *
 * <p><b>入场</b>: 候选池按艾古因子综合分预排序, 逐日扫描前 {@code scanTopN} 只,
 * 命中 R 规则触发(R2有效逆击/R3回吐完成/R4双底突破/R8缩量见底)且未被否决
 * (R1震荡放量盘整/空头逆击/出货日) → 以 firstEntryPct 首仓。
 *
 * <p><b>出场</b>(原文第六章): 严格止损 −8%; 盈利后峰值回撤15%减半/25%清仓;
 * 时间止损60日(形态未如期展开); 信号反转(动量分崩塌)退出。
 *
 * <p>理论基线: 公理四"机构=散户同一法则" — 不做基本面深筛, 仅排除亏损造假股;
 * 形态与量价结构是唯一入场依据。
 */
public final class AiguStrategy implements TradingStrategy {

    private final AiguTradeParams tp;
    private final TimingPolicy timing;
    private final KlineStore klineStore;
    private final List<ExitRule> exitRules;

    /** 策略定义 (评分入口 score + 规范 id)。 */
    private final StrategyDef def = StrategyDef.AIGU;

    /** K线实例级缓存 — 历史K线不可变, 一次拉取覆盖整个回测。 */
    private final Map<String, List<KLineBar>> barCache = new HashMap<>();

    /** 分段止盈已执行标记 — 每只每档只执行一次(+30%减1/3, +60%再减半)。 */
    private final Set<String> trimmed30 = new HashSet<>();
    private final Set<String> trimmed60 = new HashSet<>();

    /** 连亏熔断跟踪 — 持仓成本与最后可见价(组合级止损策略不可见, 只能靠持仓消失反推)。 */
    private final Map<String, Double> trackCost = new HashMap<>();
    private final Map<String, Double> trackLastPx = new HashMap<>();
    private int consecLosses;
    private LocalDate pauseUntil;

    public AiguStrategy(AiguTradeParams tp, TimingPolicy timing, KlineStore klineStore) {
        this.tp = tp;
        this.timing = timing;
        this.klineStore = klineStore;
        this.exitRules = List.of(
            new ExitRule.SignalReversal(30, StockScore::momentumScore));
    }

    @Override public String strategyId() { return def.id(); }

    @Override public double score(StockFactors factors) { return def.score(factors); }

    /** 艾古: 行业内标准化不适用 — 量价形态跨行业同构。 */
    @Override public boolean applyIndustryNormalization() { return false; }

    /** 艾古: 排除北交所。 */
    @Override public boolean excludeBse() { return true; }

    /** 质量门禁: 仅排除巨亏/高杠杆垃圾股(公理四"机构=散户", 弱基本面过滤)。 */
    @Override public boolean gatesPass(List<String> fundLines) {
        return GateService.momentumQualityPass(fundLines);
    }

    @Override
    public List<Order> evaluate(LocalDate date, MarketSnapshot snapshot,
                                 List<Position> holdings, double availableCash,
                                 List<StockScore> todayRanked) {
        var orders = new ArrayList<Order>();

        // ══ 出场: 硬止损/移动止盈交给组合级金字塔; 此处管信号反转+时间止损+加速赶顶 ══
        for (Position pos : holdings) {
            var score = findScore(pos.code(), todayRanked);
            boolean ruleExited = false;
            for (var rule : exitRules) {
                var exit = rule.check(pos, score, snapshot, date);
                var e = exit.orElse(null); if (e != null) { orders.add(e); ruleExited = true; break; }
            }
            if (ruleExited) continue;
            // 时间止损: 持有超过 maxHolding 且未获利 → 形态失败, 认输
            if (pos.holdingDays(date) > tp.maxHoldingCalendarDays() && pos.returnPct() < 0.03) {
                orders.add(new Order.Exit(pos.code(), ExitReason.TIME_STOP,
                    "时间止损 " + pos.holdingDays(date) + "天 收益"
                        + Math.round(pos.returnPct() * 1000) / 10.0 + "%"));
                continue;
            }
            // 分段止盈: 赢家分批锁定, 从根上消灭"赢转亏"(回测 688729/688039 都是 +25% 拿成亏损)
            // +30%减1/3, +60%对剩余再减半(累计减掉 2/3, 留 1/3 随移动止盈跑)
            // 注: 曾有"停滞轮动"(45/60/90天+余仓)四轮对照全部跑输无轮动对照(+8.29/+17.30/+17.30/+15.61
            // vs +20.84) — 5 槽位下任何出场时点扰动都会经波段月滚雪球, 轮动已整体删除
            double ret = pos.returnPct();
            if (ret >= 0.60 && trimmed60.add(pos.code())) {
                orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 0.5,
                    "分段止盈 +60%减半(累计锁定2/3)"));
            } else if (ret >= 0.30 && trimmed30.add(pos.code())) {
                orders.add(new Order.Adjust(pos.code(), AdjustType.REDUCE, 1.0 / 3,
                    "分段止盈 +30%减1/3锁定"));
            }
        }

        var exited = exitedCodes(orders);

        // 连亏跟踪 + 熔断: 连续 3 笔亏损离场 → 暂停开仓 7 自然日(约 5 交易日), 只出不进
        updateLossTracking(holdings, snapshot, date);
        if (pauseUntil != null && !date.isAfter(pauseUntil)) return orders;

        // ══ 入场: 扫描候选, 按入场时机评分排序 ══
        // 市况门控(公理五): 弱市不接形态突破 — 看得见的机会就是风险
        if (snapshot.trendRegime() < 1 || snapshot.timingScore() < 40) return orders;
        int targetCount = Math.min(tp.holdCount(),
            Math.max(timing.targetCount(snapshot.timingScore(), snapshot.benchmarkDrawdown60d()), 3));
        int slots = targetCount - (int) holdings.stream()
            .filter(p -> !exited.contains(p.code())).count();
        if (slots <= 0) return orders;

        // 收集所有触发信号的候选，按入场时机评分排序
        var candidates = new ArrayList<CandidateEntry>();
        Set<String> heldCodes = holdingCodes(holdings);
        int scanned = 0;
        for (StockScore s : todayRanked) {
            if (scanned >= tp.scanTopN()) break;
            if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
            scanned++;

            List<KLineBar> bars = barsThrough(s.code(), date);
            if (bars == null || bars.size() < 80) continue;

            Signals sig = AiguSignalDetector.detect(bars);
            if (!sig.entryTriggered() || sig.vetoed()) continue;

            double price = snapshot.price(s.code());
            if (price <= 0) continue;

            // 入场时机评分: 预排名分 × 0.4 + R规则置信度 × 0.6
            double baseScore = s.compositeFor(def.id());
            double signalConf = sig.entryTimingScore();
            double entryTimingScore = baseScore * 0.4 + signalConf * 0.6;

            candidates.add(new CandidateEntry(s, sig, price, entryTimingScore));
        }

        // 按入场时机评分降序排序，选择最佳入场
        candidates.sort((a, b) -> Double.compare(b.entryTimingScore, a.entryTimingScore));

        double nav = nav(holdings, availableCash);
        for (var cand : candidates) {
            if (slots <= 0) break;
            // 分级仓位: 高置信给足, 低置信降档; 20cm 股(创业/科创)首仓减半(波动大、止损宽)
            double entryPct = tp.firstEntryPct();
            if (PortfolioManager.isWideSwingCode(cand.score().code())) entryPct *= 0.5;
            double ets = cand.entryTimingScore();
            if (ets >= 60) { /* 高置信全档 */ }
            else if (ets >= 45) entryPct *= 0.7;
            else entryPct *= 0.5;
            int lots = (int) Math.max(1, Math.floor(
                nav * entryPct / cand.price() / 100));
            orders.add(new Order.Enter(cand.score().code(), cand.score().name(), lots * 100 * cand.price(), cand.price,
                "AIGU " + cand.signals().describe() + " 评分=" + Math.round(cand.entryTimingScore),
                (int) cand.entryTimingScore, lots));
            heldCodes.add(cand.score().code());
            slots--;
        }
        return orders;
    }

    /** 候选入场记录。 */
    private record CandidateEntry(
        StockScore score,
        Signals signals,
        double price,
        double entryTimingScore
    ) {}

    /**
     * 连亏跟踪 — 组合级止损/止盈在策略视野之外执行, 只能靠"持仓消失"反推。
     * 跟踪中消失且估算为亏损 → 连亏计数+1(满 3 触发 7 天暂停); 盈利消失 → 清零。
     * 价格未知(数据缺口)不计数, 避免误触发。
     */
    private void updateLossTracking(List<Position> holdings, MarketSnapshot snapshot, LocalDate date) {
        var held = new HashSet<String>();
        for (Position pos : holdings) {
            held.add(pos.code());
            trackCost.put(pos.code(), pos.avgCost());
            double px;
            try { px = snapshot.price(pos.code()); } catch (Exception ignored) { px = 0; }
            if (px > 0) trackLastPx.put(pos.code(), px);
            else if (pos.currentPrice() > 0 && !trackLastPx.containsKey(pos.code()))
                trackLastPx.put(pos.code(), pos.currentPrice());
        }
        for (String code : new ArrayList<>(trackCost.keySet())) {
            if (held.contains(code)) continue;
            double cost = trackCost.remove(code);
            double px = 0;
            try { px = snapshot.price(code); } catch (Exception ignored) { /* 缺口 */ }
            if (px <= 0) {
                Double lp = trackLastPx.get(code);
                px = lp != null ? lp : 0;
            }
            trackLastPx.remove(code);
            trimmed30.remove(code);
            trimmed60.remove(code);
            if (px > 0 && cost > 0) {
                if (px / cost - 1 < 0) {
                    consecLosses++;
                    if (consecLosses >= 3) {
                        pauseUntil = date.plusDays(7); // 约 5 个交易日
                        consecLosses = 0;
                    }
                } else {
                    consecLosses = 0;
                }
            }
        }
    }

    /** 截取 date 当日为止的日K(实例缓存, 历史不可变)。 */
    private List<KLineBar> barsThrough(String code, LocalDate date) {
        var cached = barCache.get(code);
        if (cached == null || cached.isEmpty()
                || cached.get(cached.size() - 1).date().isBefore(date.minusDays(7))) {
            var fresh = klineStore.query(code, Market.CN, KlineStore.Period.DAILY,
                date.minusDays(500), date.plusDays(10), KlineStore.ADJUST_QFQ);
            if (fresh != null && !fresh.isEmpty()) {
                barCache.put(code, fresh);
                cached = fresh;
            }
        }
        if (cached == null) return null;
        // 切片到 date 当日(防前视)
        var slice = new ArrayList<KLineBar>();
        for (var b : cached) {
            if (b.date().isAfter(date)) break;
            slice.add(b);
        }
        return slice;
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

    private static Set<String> exitedCodes(List<Order> orders) {
        var s = new HashSet<String>();
        for (Order o : orders) if (o instanceof Order.Exit x) s.add(x.code());
        return s;
    }
}
