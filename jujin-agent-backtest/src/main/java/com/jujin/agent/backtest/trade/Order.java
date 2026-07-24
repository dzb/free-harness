package com.jujin.agent.backtest.trade;

/**
 * 交易订单 — 信号层发给组合管理层的操作指令。
 * <p>不可变，创建后即确定全部参数。
 */
public sealed interface Order {

    /** 入场订单。 */
    record Enter(String code, String name, EntryMode mode, double shares,
                 double price, String reason, int score) implements Order {
        /** 按 mode 比例和 totalCash 计算 shares */
        public static Enter create(String code, String name, EntryMode mode,
                                    double totalCash, double price, String reason) {
            return create(code, name, mode, totalCash, price, reason, 50);
        }
        public static Enter create(String code, String name, EntryMode mode,
                                    double totalCash, double price, String reason, int score) {
            if (price <= 0) return null;
            double ratio = switch (mode) {
                case FULL    -> 1.0;
                case HALF    -> 0.5;
                case QUARTER -> 0.25;
                default      -> 0.25; // SCALING 等同 QUARTER
            };
            double invest = totalCash * ratio;
            double shares = invest / price;
            return new Enter(code, name, mode, shares, price, reason, score);
        }
    }

    /** 出场订单。 */
    record Exit(String code, ExitReason reason, String detail) implements Order {}

    /** 加减仓订单。 */
    record Adjust(String code, AdjustType type, double deltaRatio, String reason) implements Order {}
}
