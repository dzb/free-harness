package com.jujin.harness.strategy.aigu;

import com.jujin.harness.backtest.MarketSnapshot;
import com.jujin.harness.backtest.Position;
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
            }
        }

        var exited = exitedCodes(orders);

        // ══ 入场: 扫描候选, R 规则触发且不被否决 ══
        // 市况门控(公理五): 弱市不接形态突破 — 看得见的机会就是风险
        if (snapshot.trendRegime() < 1 || snapshot.timingScore() < 40) return orders;
        int targetCount = Math.min(tp.holdCount(),
            Math.max(timing.targetCount(snapshot.timingScore(), snapshot.benchmarkDrawdown60d()), 3));
        int slots = targetCount - (int) holdings.stream()
            .filter(p -> !exited.contains(p.code())).count();
        if (slots <= 0) return orders;

        int scanned = 0;
        Set<String> heldCodes = holdingCodes(holdings);
        for (StockScore s : todayRanked) {
            if (slots <= 0 || scanned >= tp.scanTopN()) break;
            if (heldCodes.contains(s.code()) || exited.contains(s.code())) continue;
            scanned++;

            List<KLineBar> bars = barsThrough(s.code(), date);
            if (bars == null || bars.size() < 80) continue;

            Signals sig = AiguSignalDetector.detect(bars);
            if (!sig.entryTriggered() || sig.vetoed()) continue;

            double price = snapshot.price(s.code());
            if (price <= 0) continue;

            double nav = nav(holdings, availableCash);
            int lots = (int) Math.max(1, Math.floor(
                nav * tp.firstEntryPct() / price / 100));
            orders.add(new Order.Enter(s.code(), s.name(), lots * 100 * price, price,
                "AIGU " + sig.describe(), (int) s.compositeFor(def.id()), lots));
            heldCodes.add(s.code());
            slots--;
        }
        return orders;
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
