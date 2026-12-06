package com.jujin.harness.backtest.guard;
import com.jujin.harness.backtest.report.LiveBacktestMetrics;
import com.jujin.harness.backtest.engine.BacktestEvent;

import com.jujin.freeway.ioc.event.EventBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 回撤守护 — EventBus 订阅 DailyClosed，回撤超限时触发停止。
 *
 * <p>完全外挂在引擎之外，不改 Pipeline 一行代码。
 * 校准中可避免劣化候选跑完全程，节省大量计算时间。
 */
public final class DrawdownGuard {

    private static final Logger LOG = LoggerFactory.getLogger(DrawdownGuard.class);

    /** 默认 50% 回撤上限 — 所有入口共享同一停止策略。 */
    public static final double DEFAULT_MAX_DRAWDOWN = 0.50;

    /** 挂载到 EventBus。开始监听后，最大回撤超 maxDrawdownPct 即触发 stopCollector.requestStop。 */
    public static void attach(EventBus bus, LiveBacktestMetrics metrics, double maxDrawdownPct, String runId) {
        bus.subscribeEvent(BacktestEvent.DailyClosed.class, event -> {
            if (!runId.equals(event.runId())) return; // 只处理本运行的事件
            check(metrics, maxDrawdownPct);
        });
    }

    /** 直接检查（无 EventBus 的定时任务入口也走这里）。 */
    public static boolean check(LiveBacktestMetrics metrics, double maxDrawdownPct) {
        if (metrics == null || metrics.isStopped()) return false;
        // 逐日检查只读已维护的回撤字段，不能调用 snapshot() 重算全部历史收益（O(D²)）。
        double dd = metrics.maxDrawdown();
        if (dd > maxDrawdownPct) {
            metrics.requestStop("drawdown " + pct(dd) + " > " + pct(maxDrawdownPct));
            LOG.warn("DrawdownGuard: stopped backtest at drawdown={} (threshold={})",
                pct(dd), pct(maxDrawdownPct));
            return true;
        }
        return false;
    }

    private static String pct(double d) { return Math.round(d * 100) + "%"; }

    private DrawdownGuard() {}
}
