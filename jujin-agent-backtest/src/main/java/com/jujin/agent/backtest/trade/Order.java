package com.jujin.agent.backtest.trade;

/**
 * 交易订单 — 信号层发给组合管理层的操作指令。
 * <p>不可变。Enter 携带目标投资金额而非股数，实盘股数由 Broker 计算。
 */
public sealed interface Order {

    /** 入场订单 — intendedCash=0 表示"用组合默认分配策略"。 */
    record Enter(String code, String name, double intendedCash,
                 double price, String reason, int score) implements Order {}

    /** 出场订单。 */
    record Exit(String code, ExitReason reason, String detail) implements Order {}

    /**
     * 加减仓订单。deltaRatio=比例(旧语义); lots>0 时表示金字塔按手数加仓。
     */
    record Adjust(String code, AdjustType type, double deltaRatio, String reason,
                  int lots) implements Order {
        public Adjust(String code, AdjustType type, double deltaRatio, String reason) {
            this(code, type, deltaRatio, reason, 0);
        }
    }
}
