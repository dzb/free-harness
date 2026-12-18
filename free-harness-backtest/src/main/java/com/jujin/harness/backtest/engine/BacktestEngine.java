package com.jujin.harness.backtest.engine;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.backtest.portfolio.DailyRecord;
import com.jujin.harness.backtest.report.BacktestMetrics;
import com.jujin.harness.backtest.report.BacktestLog;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.TradingCalendar;
import com.jujin.freeway.ioc.event.EventBus;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 回测引擎 — 不关心信号来源，只管按交易日推进并记账。
 *
 * <h3>输入契约</h3>
 * <ol>
 *   <li>{@link BacktestConfig} — 时空边界 + 费用</li>
 *   <li>{@link SignalProvider} — 每日决策</li>
 *   <li>{@link MarketDataAccess} — 市场数据</li>
 *   <li>{@link BacktestPortfolio} — 组合状态机</li>
 * </ol>
 *
 * <h3>信号源</h3>
 * <ul>
 *   <li>{@code ScoringSignalProvider} — 评分驱动（组合回测，strategy 模块）</li>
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
                                        MarketDataAccess market, BacktestPortfolio portfolio,
                                        EventBus eventBus) {
        // 回测期禁止任何补数/联网刷新（BacktestContext 全线程可见，覆盖批量虚拟线程）
        try (var ignored = BacktestContext.enter()) {
            return runPipelinedInner(config, provider, market, portfolio, eventBus);
        }
    }

    private BacktestResult runPipelinedInner(BacktestConfig config, SignalProvider provider,
                                               MarketDataAccess market, BacktestPortfolio portfolio,
                                               EventBus eventBus) {
        LOG.info("BacktestPipeline starting: {}-{}, initialCapital={}, benchmark={}",
            config.startDate(), config.endDate(), config.initialCapital(), config.benchmarkCode());

        // 新一轮 = 干净缓存（审计 F-5：单例实现的跨运行缓存泄漏/串味）
        market.resetRunCaches();
        if (provider != null) provider.resetRunCaches();

        String sid = provider.strategyId();
        BacktestLog.init(sid, config.startDate());
        BacktestLog.start(sid, config.startDate(), config.endDate(), config.initialCapital());

        var pipeline = new BacktestPipeline(eventBus, market);
        int plannedTradeDays = countTradingDays(config.startDate(), config.endDate());
        int tradeDays = 0;
        LocalDate d = config.startDate();

        while (!d.isAfter(config.endDate())) {
            if (!TradingCalendar.isTradingDay(d, Market.CN)) { d = d.plusDays(1); continue; }
            tradeDays++;
            pipeline.runDay(d, config, provider, portfolio);
            if (pipeline.metrics() != null && pipeline.metrics().isStopped()) break;
            d = d.plusDays(1);
        }

        if (!pipeline.benchmarkDataComplete()) {
            throw new IllegalStateException("Benchmark data unavailable for " + config.benchmarkCode()
                + "; refusing to calculate zero benchmark returns");
        }

        var records = pipeline.records();
        var metrics = computeMetrics(config, records, portfolio);
        LOG.info("BacktestPipeline done: {} tradeDays, return={}%, sharpe={}",
            tradeDays, BacktestMetrics.round2(metrics.totalReturn() * 100), BacktestMetrics.round2(metrics.sharpe()));

        BacktestLog.end(sid, metrics.totalReturn(), metrics.sharpe(),
            metrics.maxDrawdown(), metrics.totalTrades());

        boolean stopped = pipeline.metrics() != null && pipeline.metrics().isStopped();
        var outcome = new BacktestOutcome(
            config.startDate(), config.endDate(),
            records.isEmpty() ? null : records.get(0).date(),
            records.isEmpty() ? null : records.get(records.size() - 1).date(),
            plannedTradeDays, tradeDays, !stopped,
            stopped ? pipeline.stopReason() : "",
            stopped ? portfolio.positions().stream()
                .map(com.jujin.harness.backtest.execution.Position::snapshot).toList() : List.of(),
            stopped
                ? "未强制平仓；期末按最后收盘价计入净值，截断样本不可与全期样本直接排名"
                : "");
        return new BacktestResult(config, sid, records, metrics,
            computeAttribution(config, records, portfolio),
            com.jujin.harness.market.service.UniverseCoverage.UNKNOWN,
            com.jujin.harness.market.service.FactorCoverage.UNKNOWN,
            outcome,
            corporateCoverage(portfolio, market),
            market.snapshotBenchmarkCode(), market.metrics(), null);
    }

    /**
     * 收益归因 — 已实现（卖出）× 未实现（期末持仓）× 费用。
     *
     * <p>与净值对账：{@code netPnl = 已实现 + 未实现 - 费用}。期初净值取
     * {@code config.initialCapital()}；warmup 只影响指标基线，不影响真实资金盈亏。
     */
    private com.jujin.harness.backtest.report.BacktestAttribution computeAttribution(
            BacktestConfig config, List<DailyRecord> records, BacktestPortfolio portfolio) {
        if (records.isEmpty()) return com.jujin.harness.backtest.report.BacktestAttribution.EMPTY;
        var realized = portfolio.realizedPnlByCode();
        var unrealized = new java.util.LinkedHashMap<String, Double>();
        var names = new java.util.LinkedHashMap<String, String>();
        for (var p : portfolio.positions()) {
            unrealized.merge(p.code(), p.pnl(), Double::sum);
            if (p.name() != null && !p.name().isBlank()) names.put(p.code(), p.name());
        }
        var codes = new java.util.LinkedHashSet<String>();
        codes.addAll(realized.keySet());
        codes.addAll(unrealized.keySet());

        double realizedTotal = 0, unrealizedTotal = 0;
        var entries = new ArrayList<com.jujin.harness.backtest.report.BacktestAttribution.Entry>();
        double netPnl = records.get(records.size() - 1).nav() - config.initialCapital();
        for (String code : codes) {
            double r = realized.getOrDefault(code, 0.0);
            double u = unrealized.getOrDefault(code, 0.0);
            realizedTotal += r;
            unrealizedTotal += u;
            entries.add(new com.jujin.harness.backtest.report.BacktestAttribution.Entry(
                code, names.getOrDefault(code, ""), r, u, r + u,
                netPnl != 0 ? (r + u) / netPnl : 0));
        }
        entries.sort(java.util.Comparator.comparingDouble(
            (com.jujin.harness.backtest.report.BacktestAttribution.Entry e) -> -Math.abs(e.total())));
        double fees = records.stream().mapToDouble(DailyRecord::fees).sum();
        double unexplained = netPnl - (realizedTotal + unrealizedTotal - fees);
        return new com.jujin.harness.backtest.report.BacktestAttribution(
            List.copyOf(entries), realizedTotal, unrealizedTotal, fees, netPnl, unexplained);
    }

    private CorporateActionCoverage corporateCoverage(BacktestPortfolio portfolio,
                                                     MarketDataAccess market) {
        int covered = 0, empty = 0, unknown = 0, error = 0;
        for (String code : portfolio.heldCodes()) {
            var status = market.corporateEventCoverage(code, Market.CN).status();
            switch (status) {
                case COVERED -> covered++;
                case EMPTY -> empty++;
                case ERROR -> error++;
                default -> unknown++;
            }
        }
        return new CorporateActionCoverage(
            portfolio.appliedCorporateEventCount(), portfolio.corporateActionCodes().size(),
            market.corporateEventSourceAvailable(),
            portfolio.appliedCorporateEventCount() == 0
                ? "no held-position corporate action in observed range"
                : "corporate actions applied before open fills/valuation",
            covered, empty, unknown, error);
    }

    private static int countTradingDays(LocalDate start, LocalDate end) {
        int n = 0;
        for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            if (TradingCalendar.isTradingDay(d, Market.CN)) n++;
        }
        return n;
    }

    // ═══════════════════════════════════════════════════════════════
    // 绩效计算
    // ═══════════════════════════════════════════════════════════════

    private BacktestMetrics computeMetrics(BacktestConfig config, List<DailyRecord> records,
                                                BacktestPortfolio portfolio) {
        if (records.isEmpty()) return BacktestMetrics.EMPTY;

        var first = records.get(0);
        var last = records.get(records.size() - 1);
        double initialNav = config.initialCapital();
        // 预热期视为不可见：基准与组合基线都在预热结束时重置，指标只统计正式区间
        double base = config.warmupDays() > 0 && !records.isEmpty()
            ? records.get(0).nav() : initialNav;

        double totalReturn = (last.nav() - base) / base;
        double benchReturn = (last.benchmarkNav() - 1.0);

        // 年化按实际观察区间（首条记录→末条记录），不是请求区间——风控提前终止时
        // 两者可能相差数月；相同观察期的两次运行必须得到相同指标。
        long days = java.time.temporal.ChronoUnit.DAYS.between(first.date(), last.date());
        double years = Math.max(days, 1) / 365.0;
        double annReturn = 1 + totalReturn <= 0
            ? -1.0 : Math.pow(1 + totalReturn, 1 / years) - 1;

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

        // CAPM-style alpha（beta 为显式假设 BETA_ASSUMED，随 JSON 一起输出 betaAssumed）
        double benchAnnReturn = 1 + benchReturn <= 0
            ? -1.0 : Math.pow(1 + benchReturn, 1 / years) - 1;
        double alpha = annReturn - (riskFree + (benchAnnReturn - riskFree) * BacktestMetrics.BETA_ASSUMED);

        // 交易次数 = 订单数（与下方 tradeWinRate 的「完整清仓」口径不同——A12 明确区分）
        int orders = records.stream().mapToInt(r -> r.orders().size()).sum();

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
            orders);
    }

}
