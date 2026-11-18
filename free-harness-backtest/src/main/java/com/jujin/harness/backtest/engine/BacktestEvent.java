package com.jujin.harness.backtest.engine;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.backtest.portfolio.DailyRecord;

import com.jujin.harness.backtest.execution.Order;

import java.time.LocalDate;
import java.util.List;

/**
 * 回测管道事件 — 每个阶段完成后发布到 EventBus。
 *
 * <p>按实际发布顺序（与 next-day-open fill 模型一致）：
 * <ol>
 *   <li>{@link MarketDataReady} → 当日市场快照就绪</li>
 *   <li>{@link PendingOrdersFilled} → 上交易日待成交订单在本日开盘执行完成</li>
 *   <li>{@link SignalsEvaluated} → 策略基于本日收盘信号评估完成，产出交明日执行的指令</li>
 *   <li>{@link DailyClosed} → 日终估值、基准更新、记录完成</li>
 * </ol>
 */
public sealed interface BacktestEvent {

    /** ① 市场快照就绪 — 由 MarketDataPhase 发布。 */
    record MarketDataReady(
        LocalDate       date,
        MarketSnapshot  snapshot
    ) implements BacktestEvent {}

    /** ② 上交易日待成交订单在本日开盘执行完成 — 由 PendingOrderPhase 发布。 */
    record PendingOrdersFilled(
        LocalDate           date,
        List<Order>         filledOrders,   // 实际成交的订单
        BacktestPortfolio    portfolio,      // 组合状态（执行后）
        MarketSnapshot      snapshot        // 当日市场快照
    ) implements BacktestEvent {}

    /** ③ 策略信号评估完成 — 由 SignalPhase 发布。 */
    record SignalsEvaluated(
        LocalDate        date,
        List<Order>      orders,           // 策略输出的原始指令（明日执行）
        int              targetCount       // 择时目标持仓数
    ) implements BacktestEvent {}

    /** ④ 日终关闭 — 由 DailyClosePhase 发布。 */
    record DailyClosed(
        LocalDate     date,
        DailyRecord   record,
        double        benchmarkNav,
        String        runId       // 回测运行标识，用于并行候选的事件隔离
    ) implements BacktestEvent {}
}
