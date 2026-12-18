package com.jujin.harness.backtest.engine;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Position;

import com.jujin.harness.backtest.execution.Order;

import java.time.LocalDate;
import java.util.List;

/**
 * 信号源接口 — 回测引擎通过此接口获取每日的交易决策。
 *
 * <h3>实现：</h3>
 * <ul>
 *   <li>{@code ScoringSignalProvider} — 评分驱动（组合回测，strategy 模块）</li>
 * </ul>
 */
public interface SignalProvider {

    /**
     * 策略标识 — 用于日志/runId 隔离；默认实现为 custom。
     */
    default String strategyId() { return "custom"; }

    /** 跨回测内存缓存清理（引擎每轮 runPipelined 开始时调用）。 */
    default void resetRunCaches() {}

    /**
     * 每个交易日调用一次，返回当日操作指令。
     *
     * @param date          当天日期
     * @param snapshot      当天市场全貌（point-in-time）
     * @param holdings      当前持仓（不可变快照）
     * @param availableCash 可用现金
     * @return 当日买卖指令
     */
    List<Order> evaluate(
        LocalDate       date,
        MarketSnapshot  snapshot,
        List<Position>  holdings,
        double          availableCash
    );
}
