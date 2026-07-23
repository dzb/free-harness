package com.jujin.agent.backtest;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.TradingCalendar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.agent.backtest.trade.Order;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

/**
 * 回测引擎 — 不关心信号来源，只管按交易日推进并记账。
 *
 * <h3>输入契约</h3>
 * <ol>
 *   <li>{@link BacktestConfig} — 时空边界 + 费用</li>
 *   <li>{@link SignalProvider} — 每日决策</li>
 *   <li>{@link MarketDataAccess} — 市场数据</li>
 *   <li>{@link PortfolioManager} — 组合状态机</li>
 * </ol>
 *
 * <h3>两类信号源</h3>
 * <ul>
 *   <li>{@code ScoringSignalProvider} — 评分驱动（组合回测）</li>
 *   <li>{@code DiagnosisSignalProvider} — LLM 诊断驱动（单股回测，analyst 模块）</li>
 * </ul>
 */
public final class BacktestEngine {

    private static final Logger LOG = LoggerFactory.getLogger(BacktestEngine.class);

    public BacktestEngine() {}

    /**
     * 运行回测。
     *
     * @param config    时空边界 + 费用配置
     * @param provider  信号源
     * @param market    市场数据访问
     * @param portfolio 组合管理器（已初始化现金）
     * @return 回测结果
     */
    private static final FillModel DEFAULT_FILL = FillModel.nextOpen();

    public BacktestResult run(BacktestConfig config, SignalProvider provider,
                               MarketDataAccess market, PortfolioManager portfolio) {
        LOG.info("Backtest starting: {}-{}, initialCapital={}, benchmark={}",
            config.startDate(), config.endDate(), config.initialCapital(), config.benchmarkCode());

        // Dedicated backtest trading log
        String sid = provider instanceof ScoringSignalProvider sp ? sp.definition().id() : "custom";
        BacktestLogger.init(sid, config.startDate());
        BacktestLogger.start(sid, config.startDate(), config.endDate(), config.initialCapital());

        var records = new ArrayList<DailyRecord>();
        double benchmarkNav = 1.0;

        int tradeDays = 0;
        LocalDate d = config.startDate();
        var pendingOrders = new ArrayList<Order>();
        while (!d.isAfter(config.endDate())) {
            if (!TradingCalendar.isTradingDay(d, Market.CN)) { d = d.plusDays(1); continue; }
            tradeDays++;

            // 1. 获取今日市场快照(含收盘价)
            var snapshot = market.snapshot(d, Market.CN);

            // 2. 执行上交易日的待成交订单(次日开盘成交, 消除前视偏差)
            List<Order> todayExecuted;
            if (!pendingOrders.isEmpty()) {
                var fillPrices = new HashMap<String, Double>();
                for (var o : pendingOrders) {
                    String code = (o instanceof Order.Enter e) ? e.code()
                        : (o instanceof Order.Exit x) ? x.code()
                        : (o instanceof Order.Adjust a) ? a.code() : "";
                    if (code.isEmpty()) continue;
                    double fp = DEFAULT_FILL.fillPrice(code, d, Market.CN, market);
                    if (fp > 0) fillPrices.put(code, fp);
                }
                portfolio.apply(pendingOrders, snapshot, config, fillPrices);
                todayExecuted = List.copyOf(portfolio.executedToday());
                pendingOrders.clear();
            } else {
                todayExecuted = List.of();
            }

            // 3. 调策略: 今日收盘后决策
            var orders = provider.evaluate(d, snapshot,
                portfolio.positions(), portfolio.availableCash());

            if (!orders.isEmpty()) {
                LOG.info("── 交易日 {}: 策略产生 {} 笔指令 (持仓{}只, 可用现金{}) ──",
                    d, orders.size(), portfolio.positionCount(), round2(portfolio.availableCash()));
                for (var o : orders) {
                    BacktestLogger.order(d, orderCode(o), orderAction(o), orderPrice(o), orderShares(o), orderReason(o));
                }
            }

            // 保存待成交(次日开盘再执行)
            pendingOrders.addAll(orders);

            // 4. 按收盘价重估
            portfolio.revalue(snapshot);

            // 5. 基准累计
            double benchPercentChange = computeBenchmarkClosePrice(market, config.benchmarkCode(), d, Market.CN);
            benchmarkNav *= (1 + benchPercentChange);

            // 6. 记录
            double totalPositionValue = portfolio.positions().stream()
                .mapToDouble(Position::marketValue).sum();
            records.add(new DailyRecord(d, portfolio.nav(), benchmarkNav,
                portfolio.availableCash(), totalPositionValue,
                portfolio.todayFees(), portfolio.positions(), todayExecuted));

            if (tradeDays % 50 == 0) {
                LOG.info("  day {}: nav={}, bench={}, positions={}",
                    d, round4(portfolio.nav()), round4(benchmarkNav), portfolio.positionCount());
            }
            if (tradeDays % 5 == 0) {
                BacktestLogger.daily(d, portfolio.nav(), benchmarkNav, portfolio.positionCount(), portfolio.availableCash());
            }

            d = d.plusDays(1);
        }

        var metrics = computeMetrics(config, records);
        LOG.info("Backtest done: {} tradeDays, return={}%, sharpe={}",
            tradeDays, round2(metrics.totalReturn() * 100), round2(metrics.sharpe()));

        String strategyId = provider instanceof ScoringSignalProvider sp
            ? sp.definition().id() : "unknown";

        BacktestLogger.end(strategyId, metrics.totalReturn(), metrics.sharpe(), metrics.maxDrawdown(), metrics.totalTrades());

        return new BacktestResult(config, strategyId, records, metrics);
    }

    // ── Order field helpers for logging ─────────────────────

    private static String orderCode(Order o) {
        return switch (o) {
            case Order.Enter e -> e.code();
            case Order.Exit x -> x.code();
            case Order.Adjust a -> a.code();
        };
    }
    private static String orderAction(Order o) {
        return switch (o) {
            case Order.Enter e -> "ENTER(" + e.mode() + ")";
            case Order.Exit x -> "EXIT(" + x.reason() + ")";
            case Order.Adjust a -> "ADJUST(" + a.type() + ")";
        };
    }
    private static double orderPrice(Order o) {
        return switch (o) {
            case Order.Enter e -> e.price();
            default -> 0;
        };
    }
    private static int orderShares(Order o) {
        return switch (o) {
            case Order.Enter e -> (int) e.shares();
            default -> 0;
        };
    }
    private static String orderReason(Order o) {
        return switch (o) {
            case Order.Enter e -> e.reason() != null ? e.reason() : "";
            case Order.Exit x -> x.detail();
            case Order.Adjust a -> a.reason();
        };
    }

    // ═══════════════════════════════════════════════════════════════
    // 绩效计算
    // ═══════════════════════════════════════════════════════════════

    private BacktestMetrics computeMetrics(BacktestConfig config, ArrayList<DailyRecord> records) {
        if (records.isEmpty()) return BacktestMetrics.EMPTY;

        var first = records.get(0);
        var last = records.get(records.size() - 1);
        double initialNav = config.initialCapital();

        double totalReturn = (last.nav() - initialNav) / initialNav;
        double benchReturn = (last.benchmarkNav() - 1.0);

        // 年化
        long days = java.time.temporal.ChronoUnit.DAYS.between(config.startDate(), config.endDate());
        double years = Math.max(days / 365.0, 0.1);
        double annReturn = Math.pow(1 + totalReturn, 1 / years) - 1;

        // 期间收益
        double[] returns = new double[records.size()];
        double prevNav = initialNav;
        for (int i = 0; i < records.size(); i++) {
            returns[i] = prevNav > 0 ? (records.get(i).nav() - prevNav) / prevNav : 0;
            prevNav = records.get(i).nav();
        }

        // 夏普
        double riskFree = 0.025;
        double avgRet = Arrays.stream(returns).average().orElse(0);
        double variance = returns.length > 1
            ? Arrays.stream(returns).map(r -> Math.pow(r - avgRet, 2)).sum() / (returns.length - 1)
            : 0;
        double stdRet = Math.sqrt(variance);
        double annualFactor = Math.sqrt(252.0);
        double sharpe = stdRet > 0 ? (avgRet * 252 - riskFree) / (stdRet * annualFactor) : 0;

        // Sortino (只考虑下行标准差)
        double downVar = returns.length > 1
            ? Arrays.stream(returns).filter(r -> r < 0).map(r -> Math.pow(r, 2)).sum() / (returns.length - 1)
            : 0;
        double downStd = Math.sqrt(downVar);
        double sortino = downStd > 0 ? (avgRet * 252 - riskFree) / (downStd * annualFactor) : 0;

        // 最大回撤
        double peak = initialNav, maxDd = 0;
        for (var r : records) {
            if (r.nav() > peak) peak = r.nav();
            double dd = (peak - r.nav()) / peak;
            if (dd > maxDd) maxDd = dd;
        }

        // Calmar
        double calmar = maxDd > 0 ? annReturn / maxDd : 0;

        // 胜率（按日）
        long winDays = Arrays.stream(returns).filter(r -> r > 0).count();
        double winRate = returns.length > 0 ? (double) winDays / returns.length : 0;

        // Alpha (beta=0.8 假设)
        double benchAnnReturn = Math.pow(1 + benchReturn, 1 / years) - 1;
        double alpha = annReturn - (riskFree + (benchAnnReturn - riskFree) * 0.8);

        // 交易次数
        int trades = records.stream().mapToInt(r -> r.orders().size()).sum();

        return new BacktestMetrics(
            Math.round(totalReturn * 10000) / 10000.0,
            Math.round(annReturn * 10000) / 10000.0,
            Math.round(benchReturn * 10000) / 10000.0,
            Math.round(alpha * 10000) / 10000.0,
            Math.round(sharpe * 100) / 100.0,
            Math.round(sortino * 100) / 100.0,
            Math.round(maxDd * 10000) / 10000.0,
            Math.round(calmar * 100) / 100.0,
            Math.round(winRate * 1000) / 1000.0,
            records.size(),
            trades);
    }

    private double computeBenchmarkClosePrice(MarketDataAccess market, String code,
                                               LocalDate date, Market mkt) {
        var p1 = market.closingPrice(code, mkt, date.minusDays(1));
        var p2 = market.closingPrice(code, mkt, date);
        if (p1.isEmpty() || p2.isEmpty()) return 0;
        return (p2.getAsDouble() - p1.getAsDouble()) / p1.getAsDouble();
    }

    private static double round4(double v) { return Math.round(v * 10000) / 10000.0; }
    private static double round2(double v) { return Math.round(v * 100) / 100.0; }
}
