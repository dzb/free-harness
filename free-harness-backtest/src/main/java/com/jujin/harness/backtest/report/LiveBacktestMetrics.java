package com.jujin.harness.backtest.report;
import com.jujin.harness.backtest.engine.BacktestEvent;

import com.jujin.freeway.ioc.event.EventBus;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.List;


/**
 * 实时指标收集器 — EventBus 订阅 DailyClosed，增量计算 Sharpe/回撤/收益。
 *
 * <p>在任何时刻调用 {@link #snapshot()} 可获得当前累计指标，
 * 无需等待回测完整结束。校准中可据此提前终止劣化候选。
 */
public final class LiveBacktestMetrics {

    private double initialCapital;
    private double peakNav;
    private double prevNav;
    private double maxDrawdown;
    private int winDays;
    private final List<Double> returns = new ArrayList<>(512);
    private AtomicBoolean stopped = new AtomicBoolean(false);
    private String stopReason = "";

    /**
     * 从 EventBus 订阅 DailyClosed 并开始收集。
     * 只处理属于本回测运行（runId）的事件，避免并行候选之间串扰。
     */
    public static LiveBacktestMetrics attach(EventBus bus, double initialCapital, String runId) {
        var m = new LiveBacktestMetrics();
        m.initialCapital = initialCapital;
        m.peakNav = initialCapital;
        m.prevNav = initialCapital;
        bus.subscribeEvent(BacktestEvent.DailyClosed.class, event -> {
            if (runId.equals(event.runId())) m.onDailyClosed(event);
        });
        return m;
    }

    /** 无 EventBus 时的占位实例（仅用于 isStopped 判断，不收集数据）。 */
    public static LiveBacktestMetrics detached(double initialCapital) {
        var m = new LiveBacktestMetrics();
        m.initialCapital = initialCapital;
        m.peakNav = initialCapital;
        m.prevNav = initialCapital;
        return m;
    }

    /** 预热结束后重置基线：预热期不进入绩效统计。 */
    public void resetBaseline(double nav) {
        initialCapital = nav;
        peakNav = nav;
        prevNav = nav;
        maxDrawdown = 0;
        winDays = 0;
        returns.clear();
    }

    /** 无 EventBus 的入口（定时任务）由管道直接喂日记录，停止策略与总线入口一致。 */
    public void record(com.jujin.harness.backtest.portfolio.DailyRecord r) {
        onDailyClosed(r);
    }

    private void onDailyClosed(BacktestEvent.DailyClosed event) {
        onDailyClosed(event.record());
    }

    private void onDailyClosed(com.jujin.harness.backtest.portfolio.DailyRecord r) {
        double nav = r.nav();

        // 日收益率
        double dailyReturn = prevNav > 0 ? (nav - prevNav) / prevNav : 0;
        returns.add(dailyReturn);
        if (dailyReturn > 0) winDays++;
        prevNav = nav;

        // 最大回撤
        if (nav > peakNav) peakNav = nav;
        double dd = peakNav > 0 ? (peakNav - nav) / peakNav : 0;
        if (dd > maxDrawdown) maxDrawdown = dd;
    }

    // ═══════════════════════════════════════════════════════════════
    // 快照查询
    // ═══════════════════════════════════════════════════════════════

    public MetricsSnapshot snapshot() {
        int n = returns.size();
        double totalReturn = prevNav > 0 ? (prevNav - initialCapital) / initialCapital : 0;
        double avgRet = returns.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double variance = n > 1 ? returns.stream().mapToDouble(r -> Math.pow(r - avgRet, 2)).sum() / (n - 1) : 0;
        double stdRet = Math.sqrt(variance);
        double annualFactor = Math.sqrt(252.0);
        double sharpe = stdRet > 0 ? (avgRet * 252 - 0.025) / (stdRet * annualFactor) : 0;

        double downVar = n > 1 ? returns.stream().filter(r -> r < 0).mapToDouble(r -> r * r).sum() / (n - 1) : 0;
        double sortino = Math.sqrt(downVar) > 0 ? (avgRet * 252 - 0.025) / (Math.sqrt(downVar) * annualFactor) : 0;

        double winRate = n > 0 ? (double) winDays / n : 0;

        return new MetricsSnapshot(
            BacktestMetrics.round4(totalReturn), BacktestMetrics.round4(avgRet * 252), round(sharpe, 2), round(sortino, 2),
            BacktestMetrics.round4(maxDrawdown), round(winRate, 3), n, stopped.get(), stopReason);
    }

    public boolean isStopped() { return stopped.get(); }

    /** 已维护的最大回撤（O(1)），供回撤守护逐日读取，避免每次重算完整快照。 */
    public double maxDrawdown() { return maxDrawdown; }
    public String stopReason() { return stopReason; }
    public void requestStop(String reason) { stopped.set(true); stopReason = reason; }

    // ═══════════════════════════════════════════════════════════════
    // 数据类
    // ═══════════════════════════════════════════════════════════════

    public record MetricsSnapshot(
        double totalReturn, double annualizedReturn, double sharpe, double sortino,
        double maxDrawdown, double winRate, int periods,
        boolean stopped, String stopReason
    ) {}

    private static double round(double v, int scale) {
        double factor = Math.pow(10, scale);
        return Math.round(v * factor) / factor;
    }
}
