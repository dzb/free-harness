package com.jujin.harness.backtest.execution;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 单笔真实成交 — 与策略订单区分：订单是意图，成交才有实际股数、价格与费用。
 *
 * <p>{@code signalDate} 是订单生成日，{@code fillDate} 是实际成交日；两者在
 * next-open 成交模型下通常相差一个交易日。回测流水必须按此记录，
 * 不能用原 {@link Order} 的价格冒充成交价。
 */
public record Fill(
    LocalDate signalDate,
    LocalDate fillDate,
    String    orderId,    // 原策略/风控订单的稳定标识
    LocalDateTime fillTime, // 成交时间（有分钟线时取实际首根分钟，否则模型开盘）
    String    fillTimeSource, // MINUTE_M1/MINUTE_M5/MODEL_OPEN
    String    code,
    String    name,
    FillType  type,
    double    shares,     // 实际成交股数（已按整手/资金约束截断）
    double    price,      // 实际成交价
    double    amount,     // 成交金额（买入投入 / 卖出所得，未扣费用）
    double    fee,        // 该笔费用
    String    reason
) {
    /** 兼容旧 10 参构造。 */
    public Fill(LocalDate signalDate, LocalDate fillDate, String code, String name,
                FillType type, double shares, double price, double amount, double fee,
                String reason) {
        this(signalDate, fillDate, "", fillDate != null ? fillDate.atTime(9, 30) : null,
            "MODEL_OPEN", code, name, type, shares, price, amount, fee, reason);
    }

    /** 现金流方向：买入类为负，卖出类为正。 */
    public double netCashFlow() {
        double gross = amount + fee;
        return switch (type) {
            case ENTER, ADD, BUY_BACK -> -gross;
            case EXIT, REDUCE -> amount - fee;
        };
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("signalDate", signalDate != null ? signalDate.toString() : null);
        m.put("fillDate", fillDate != null ? fillDate.toString() : null);
        m.put("fillTime", fillTime != null ? fillTime.toString() : null);
        m.put("fillTimeSource", fillTimeSource);
        m.put("orderId", orderId);
        m.put("type", type.name());
        m.put("code", code);
        m.put("name", name);
        m.put("shares", Math.round(shares));
        m.put("price", Math.round(price * 10000) / 10000.0);
        m.put("amount", Math.round(amount * 100) / 100.0);
        m.put("fee", Math.round(fee * 100) / 100.0);
        m.put("netCashFlow", Math.round(netCashFlow() * 100) / 100.0);
        m.put("reason", reason);
        return m;
    }

    /** 成交方向 — 与订单类型对应。 */
    public enum FillType { ENTER, EXIT, ADD, REDUCE, BUY_BACK }
}
