package com.jujin.agent.backtest;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.TradingCalendar;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.jujin.agent.backtest.trade.Order;

import com.jujin.freeway.ioc.EventBus;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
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
     * 运行回测（管道式 — 推荐）。
     *
     * <p>通过 {@link BacktestPipeline} 分阶段执行，EventBus 发布事件。
     * 日志/指标通过 EventBus 订阅解耦。
     *
     * @param config    时空边界 + 费用配置
     * @param provider  信号源
     * @param market    市场数据访问
     * @param portfolio 组合管理器
     * @param eventBus  EventBus 实例（为 null 时退化到传统 run）
     * @return 回测结果
     */
    public BacktestResult runPipelined(BacktestConfig config, SignalProvider provider,
                                        MarketDataAccess market, PortfolioManager portfolio,
                                        EventBus eventBus) {
        LOG.info("BacktestPipeline starting: {}-{}, initialCapital={}, benchmark={}",
            config.startDate(), config.endDate(), config.initialCapital(), config.benchmarkCode());

        String sid = provider instanceof ScoringSignalProvider sp ? sp.definition().id() : "custom";
        BacktestLogger.init(sid, config.startDate());
        BacktestLogger.start(sid, config.startDate(), config.endDate(), config.initialCapital());

        var pipeline = new BacktestPipeline(eventBus, market);
        int tradeDays = 0;
        LocalDate d = config.startDate();

        while (!d.isAfter(config.endDate())) {
            if (!TradingCalendar.isTradingDay(d, Market.CN)) { d = d.plusDays(1); continue; }
            tradeDays++;
            pipeline.runDay(d, config, provider, portfolio);
            if (pipeline.metrics() != null && pipeline.metrics().isStopped()) break;
            d = d.plusDays(1);
        }

        var records = pipeline.records();
        var metrics = computeMetrics(config, records, portfolio);
        LOG.info("BacktestPipeline done: {} tradeDays, return={}%, sharpe={}",
            tradeDays, round2(metrics.totalReturn() * 100), round2(metrics.sharpe()));

        BacktestLogger.end(sid, metrics.totalReturn(), metrics.sharpe(),
            metrics.maxDrawdown(), metrics.totalTrades());

        return new BacktestResult(config, sid, records, metrics);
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
            case Order.Enter e -> "ENTER(score=" + e.score() + ")";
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
            case Order.Enter e -> e.price() > 0 ? (int)(e.intendedCash() / e.price()) : 0;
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

    private BacktestMetrics computeMetrics(BacktestConfig config, List<DailyRecord> records,
                                                PortfolioManager portfolio) {
        if (records.isEmpty()) return BacktestMetrics.EMPTY;

        var first = records.get(0);
        var last = records.get(records.size() - 1);
        double initialNav = config.initialCapital();
        // 预热期视为不可见：基准与组合基线都在预热结束时重置，指标只统计正式区间
        double base = config.warmupDays() > 0 && !records.isEmpty()
            ? records.get(0).nav() : initialNav;

        double totalReturn = (last.nav() - base) / base;
        double benchReturn = (last.benchmarkNav() - 1.0);

        // 年化
        long days = java.time.temporal.ChronoUnit.DAYS.between(config.startDate(), config.endDate());
        double years = Math.max(days / 365.0, 0.1);
        double annReturn = Math.pow(1 + totalReturn, 1 / years) - 1;

        // 期间收益
        double[] returns = new double[records.size()];
        double prevNav = base;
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
        double peak = base, maxDd = 0;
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

        // 按交易维度的胜率
        double tradeWinRate = portfolio.totalExits() > 0
            ? (double) portfolio.winningTrades() / portfolio.totalExits()
            : 0;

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
            Math.round(tradeWinRate * 1000) / 1000.0,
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
