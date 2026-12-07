package com.jujin.harness.backtest.engine;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.backtest.portfolio.DailyRecord;
import com.jujin.harness.backtest.report.LiveBacktestMetrics;
import com.jujin.harness.backtest.execution.Fill;
import com.jujin.harness.backtest.execution.FillModel;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.guard.DrawdownGuard;
import com.jujin.harness.backtest.report.BacktestMetrics;

import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.market.Market;
import com.jujin.freeway.ioc.event.EventBus;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 管道式回测引擎 — 每个交易日推进 5 个阶段，通过 EventBus 发布事件。
 *
 * <pre>
 * 阶段流程（一日）:
 *  ① MarketDataPhase  → publish MarketDataReady
 *  ② PendingOrderPhase → publish PendingOrdersFilled（上日信号今日执行）
 *  ③ SignalPhase      → publish SignalsEvaluated（今日信号明日执行）
 *  ④ ValuationPhase   → revalue portfolio (不发布事件)
 *  ⑤ DailyClosePhase  → publish DailyClosed
 * </pre>
 */
public final class BacktestPipeline {

    private static final Logger LOG = LoggerFactory.getLogger(BacktestPipeline.class);

    private final EventBus eventBus;
    private final MarketDataAccess marketDataAccess;
    private final ArrayList<Order> pendingOrders = new ArrayList<>();
    /** 待执行订单 → 信号生成日（IdentityHashMap，避免相同字段订单互相覆盖）。 */
    private final java.util.IdentityHashMap<Order, LocalDate> pendingSignalDates =
        new java.util.IdentityHashMap<>();
    private final java.util.IdentityHashMap<Order, String> pendingOrderIds =
        new java.util.IdentityHashMap<>();
    private long orderSeq;

    /** 基准累计净值。 */
    private double benchmarkNav = 1.0;
    /** 基准数据是否在整个回测期间可用。 */
    private boolean benchmarkMissing;

    /** 逐日记录。 */
    private final ArrayList<DailyRecord> records = new ArrayList<>();

    /** 基准代码（用于记录/日志）。 */
    private String benchmarkCode = "000905";

    /** 预热剩余交易日数。-1 = 未初始化。 */
    private int warmupRemaining = -1;

    /** 实时指标收集器。 */
    private LiveBacktestMetrics metrics;

    /** 本回测运行的唯一标识（并行候选隔离用）。 */
    private final String runId;

    public BacktestPipeline(EventBus eventBus, MarketDataAccess marketDataAccess) {
        this.eventBus = eventBus;
        this.marketDataAccess = marketDataAccess;
        this.runId = UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * 运行一个交易日的完整管道。
     */
    public void runDay(LocalDate d, BacktestConfig config,
                        SignalProvider provider,
                        BacktestPortfolio portfolio) {
        benchmarkCode = config.benchmarkCode();

        // 首次运行：挂载实时指标 + 回撤守护
        if (metrics == null && eventBus != null) {
            metrics = LiveBacktestMetrics.attach(eventBus, config.initialCapital(), runId);
            if (config.maxDrawdownPct() > 0) {
                DrawdownGuard.attach(eventBus, metrics, config.maxDrawdownPct(), runId);
            }
        } else if (metrics == null) {
            metrics = LiveBacktestMetrics.detached(config.initialCapital());
        }
        if (metrics.isStopped()) return; // 已被风控停止

        // 预热期初始化（只触发一次）
        if (warmupRemaining < 0 && config.warmupDays() > 0) {
            warmupRemaining = config.warmupDays();
            LOG.info("Warmup starting: {} days", warmupRemaining);
        }
        boolean warmingUp = warmupRemaining > 0;
        if (warmingUp) warmupRemaining--;

        // ══ ① 市场数据 ══
        var snapshot = marketDataAccess.snapshot(d, Market.CN);
        publish(new BacktestEvent.MarketDataReady(d, snapshot));

        // 公司行动必须先于开盘成交和收盘估值：送转改变股数，分红改变现金。
        if (!warmingUp) portfolio.applyCorporateActions(d, marketDataAccess, Market.CN);

        // 预热只允许加载/计算数据，不允许订单、风险调仓或现金变化进入正式区间。
        // 仍调用一次信号源以预热评分缓存，但丢弃所有订单。
        if (warmingUp) {
            portfolio.beginDay();
            try {
                provider.evaluate(d, snapshot, portfolio.positions(), portfolio.availableCash());
            } catch (Exception e) {
                LOG.debug("Backtest {}: warmup signal evaluation failed on {}: {}",
                    runId, d, e.getMessage());
            }
            pendingOrders.clear();
            pendingSignalDates.clear();
            pendingOrderIds.clear();
            return;
        }

        // ══ ② 执行待成交订单 ══
        portfolio.beginDay();
        if (!pendingOrders.isEmpty()) {
            var fillPrices = new java.util.HashMap<String, Double>();
            var fill = FillModel.nextOpen();
            for (var o : pendingOrders) {
                String code = orderCode(o);
                if (code.isEmpty()) continue;
                double fp = fill.fillPrice(code, d, Market.CN, marketDataAccess);
                if (fp > 0) fillPrices.put(code, fp);
            }
            // 无成交价（数据缺失）的订单直接作废，绝不回落收盘价幽灵成交
            var fillable = pendingOrders.stream()
                .filter(o -> fillPrices.containsKey(orderCode(o)))
                .toList();
            if (fillable.size() < pendingOrders.size()) {
                LOG.warn("Backtest {}: {} orders skipped (no fill price on {})",
                    runId, pendingOrders.size() - fillable.size(), d);
            }
            var signalDates = new java.util.IdentityHashMap<Order, LocalDate>();
            var orderIds = new java.util.IdentityHashMap<Order, String>();
            var fillTimes = new java.util.IdentityHashMap<Order, MarketDataAccess.FillTime>();
            for (var o : fillable) {
                signalDates.put(o, pendingSignalDates.getOrDefault(o, d));
                orderIds.put(o, pendingOrderIds.getOrDefault(o, ""));
                fillTimes.put(o, marketDataAccess.fillTime(orderCode(o), d));
            }
            portfolio.apply(fillable, snapshot, config, fillPrices, signalDates, orderIds, fillTimes);
            pendingOrders.clear();
            pendingSignalDates.clear();
            pendingOrderIds.clear();
        }
        List<Order> todayFilled = List.copyOf(portfolio.executedToday());
        List<Fill> todayFills = portfolio.fillsToday();
        publish(new BacktestEvent.PendingOrdersFilled(d, todayFilled, portfolio, snapshot));

        // ══ ③ 估值（先于信号——审计 2026-11-18 P1-2②：旧顺序策略侧读到的
        //     returnPct/marketValue 是昨日收盘估值，慢一天；收盘价收盘后已知，
        //     先 revalue 不构成前视。aigu 标定记录 V11 已指出，此处落码）══
        portfolio.revalue(snapshot);

        // ══ ④ 策略信号 ══
        var orders = provider.evaluate(d, snapshot,
            portfolio.positions(), portfolio.availableCash());
        var fresh = dedupePending(orders, pendingOrders);
        pendingOrders.addAll(fresh);
        for (var o : fresh) {
            pendingSignalDates.put(o, d);
            pendingOrderIds.put(o, runId + "-o" + (++orderSeq));
        }
        publish(new BacktestEvent.SignalsEvaluated(d, orders, 0));

        // 每日风控/金字塔加仓: 基于当日收盘评估, 生成订单次日开盘成交(T+1, 无前视)
        var riskOrders = dedupePending(portfolio.generateRiskOrders(snapshot, d), pendingOrders);
        pendingOrders.addAll(riskOrders);
        for (var o : riskOrders) {
            pendingSignalDates.put(o, d);
            pendingOrderIds.put(o, runId + "-o" + (++orderSeq));
        }

        // ══ ⑤ 基准累积（每日一次） ══
        double benchChange = computeBenchmarkChange(marketDataAccess, config.benchmarkCode(), d);
        benchmarkNav *= (1 + benchChange);

        // 预热结束：重置基准 NAV
        if (!warmingUp && warmupRemaining <= 0 && config.warmupDays() > 0 && records.isEmpty()) {
            benchmarkNav = 1.0;
            metrics.resetBaseline(portfolio.nav());
            LOG.info("Warmup complete at {}, benchmark NAV + metrics baseline reset", d);
        }

        // 预热期间跳过记录（但订单/信号/估值已执行）
        if (warmingUp) return;

        // ══ ⑥ 日终记录 ══
        double totalPositionValue = portfolio.positions().stream()
            .mapToDouble(Position::marketValue).sum();
        var record = new DailyRecord(d, portfolio.nav(), benchmarkNav,
            portfolio.availableCash(), totalPositionValue,
            portfolio.todayFees(),
            portfolio.positions().stream().map(Position::snapshot).toList(),
            todayFilled, todayFills);
        records.add(record);
        // 无 EventBus 的入口（定时任务）也要更新实时指标并执行同一回撤停止策略；
        // 有总线时由 DailyClosed 订阅更新，再统一 check（重复 check 是幂等的）。
        if (eventBus == null) metrics.record(record);
        publish(new BacktestEvent.DailyClosed(d, record, benchmarkNav, runId));
        if (config.maxDrawdownPct() > 0) {
            DrawdownGuard.check(metrics, config.maxDrawdownPct());
        }

        if (records.size() % 50 == 0) {
            LOG.info("  day {}: nav={}, bench={}, positions={}",
                d, BacktestMetrics.round4(portfolio.nav()), BacktestMetrics.round4(benchmarkNav), portfolio.positionCount());
        }
    }

    /** 收集所有已产生的记录。 */
    public List<DailyRecord> records() { return List.copyOf(records); }
    public double benchmarkNav() { return benchmarkNav; }
    public boolean benchmarkDataComplete() { return !benchmarkMissing; }
    public LiveBacktestMetrics metrics() { return metrics; }
    public String stopReason() {
        return metrics == null ? "" : metrics.snapshot().stopReason();
    }
    public void reset() {
        pendingOrders.clear(); pendingSignalDates.clear(); pendingOrderIds.clear();
        benchmarkNav = 1.0; benchmarkMissing = false;
        records.clear(); warmupRemaining = -1; metrics = null;
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════════

    private static String orderCode(Order o) {
        return switch (o) {
            case Order.Enter e -> e.code();
            case Order.Exit x -> x.code();
            case Order.Adjust a -> a.code();
        };
    }

    /**
     * T+1 订单去重: 待执行订单尚未成交期间, 策略每天都会对同一持仓重复发单
     * (尤其熊市空仓/信号反转), 导致重复订单与虚高费用。已计划退出的 code 不再接受
     * 任何新订单; 已计划买入的 code 不再重复买入。
     */
    private static List<Order> dedupePending(List<Order> fresh, List<Order> pending) {
        var exiting = new java.util.HashSet<String>();
        var entering = new java.util.HashSet<String>();
        for (var o : pending) {
            if (o instanceof Order.Exit x) exiting.add(x.code());
            if (o instanceof Order.Enter e) entering.add(e.code());
        }
        var out = new ArrayList<Order>();
        for (var o : fresh) {
            String code = orderCode(o);
            if (exiting.contains(code)) continue;      // 已计划退出, 一切订单作废
            if (o instanceof Order.Enter && entering.contains(code)) continue;
            out.add(o);
        }
        return out;
    }

    private double computeBenchmarkChange(MarketDataAccess market, String code, LocalDate d) {
        // 基准走独立指数命名空间（KLineMarketDataAccess.benchmarkClose），不再混用个股 K 线
        var p1 = market.benchmarkClose(code, d.minusDays(1));
        var p2 = market.benchmarkClose(code, d);
        if (p1.isEmpty() || p2.isEmpty()) {
            benchmarkMissing = true;
            return 0;
        }
        return (p2.getAsDouble() - p1.getAsDouble()) / p1.getAsDouble();
    }

    private void publish(Object event) { if (eventBus != null) eventBus.publishEvent(event); }

}
