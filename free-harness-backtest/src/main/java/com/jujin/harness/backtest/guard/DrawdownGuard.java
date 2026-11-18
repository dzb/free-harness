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

    /** 挂载到 EventBus。开始监听后，最大回撤超 maxDrawdownPct 即触发 stopCollector.requestStop。 */
    public static void attach(EventBus bus, LiveBacktestMetrics metrics, double maxDrawdownPct, String runId) {
        bus.subscribeEvent(BacktestEvent.DailyClosed.class, event -> {
            if (!runId.equals(event.runId())) return; // 只处理本运行的事件
            var snap = metrics.snapshot();
            if (snap.maxDrawdown() > maxDrawdownPct) {
                metrics.requestStop("drawdown " + pct(snap.maxDrawdown()) + " > " + pct(maxDrawdownPct));
                LOG.warn("DrawdownGuard: stopped backtest at drawdown={} (threshold={})",
                    pct(snap.maxDrawdown()), pct(maxDrawdownPct));
            }
        });
    }

    private static String pct(double d) { return Math.round(d * 100) + "%"; }

    private DrawdownGuard() {}
}
