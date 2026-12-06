package com.jujin.harness.backtest.portfolio;
import com.jujin.harness.backtest.execution.Position;

import com.jujin.harness.backtest.execution.Fill;
import com.jujin.harness.backtest.execution.Order;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;


/**
 * 回测每日记录 — 一天的持仓、净值、订单完整快照。
 */
public record DailyRecord(
    LocalDate      date,
    double         nav,               // 当日总资产
    double         benchmarkNav,       // 基准累计净值
    double         cash,               // 现金余额
    double         positionValue,      // 持仓市值
    double         fees,               // 当日费用
    List<Position> positions,          // 当日收市后持仓
    List<Order>    orders,             // 当日执行的订单意图（兼容旧调用）
    List<Fill>     fills               // 当日真实成交流水（实际股数/价格/费用）
) {
    /** 兼容旧 8 参构造（无成交流水）。 */
    public DailyRecord(LocalDate date, double nav, double benchmarkNav, double cash,
                       double positionValue, double fees, List<Position> positions,
                       List<Order> orders) {
        this(date, nav, benchmarkNav, cash, positionValue, fees, positions, orders, List.of());
    }
    public Map<String, Object> toJson() {
        return toJson(1.0);
    }

    /**
     * 序列化。money 字段按 {@code base}(初始资金)归一化为 1.0 基准的净值指数，
     * 使前端「组合净值」与「基准净值」(始终 1.0 起)同尺度可比——
     * 与内部使用的真实资金规模解耦（真实规模只用于日志里的真实股数/金额）。
     */
    public Map<String, Object> toJson(double base) {
        double b = base > 0 ? base : 1.0;
        var m = new LinkedHashMap<String, Object>();
        m.put("date", date.toString());
        m.put("nav", Math.round(nav / b * 10000) / 10000.0);
        m.put("benchmarkNav", Math.round(benchmarkNav * 10000) / 10000.0);
        m.put("cash", Math.round(cash / b * 10000) / 10000.0);
        m.put("positionValue", Math.round(positionValue / b * 10000) / 10000.0);
        m.put("fees", Math.round(fees / b * 100000) / 100000.0);
        m.put("positionCount", positions.size());
        if (!fills.isEmpty()) {
            // 流水以真实成交为准：实际成交价/股数/费用，不用原订单的收盘信号价。
            m.put("orders", fills.stream().map(Fill::toJson).toList());
        } else if (!orders.isEmpty()) {
            m.put("orders", orders.stream().map(this::orderToJson).toList());
        }
        if (!positions.isEmpty()) {
            m.put("positions", positions.stream().map(this::posToJson).toList());
        }
        return m;
    }

    private Map<String, Object> orderToJson(Order o) {
        var m = new LinkedHashMap<String, Object>();
        switch (o) {
            case Order.Enter e -> {
                m.put("type", "ENTER");
                m.put("code", e.code());
                m.put("name", e.name());
                // 从持仓中取实际执行股数（策略订单 shares 可能为 0，由 PM 计算）
                double actualShares = positions.stream()
                    .filter(p -> p.code().equals(e.code()))
                    .findFirst().map(Position::shares).orElse(0.0);
                m.put("shares", Math.round(actualShares));
                m.put("price", Math.round(e.price() * 100) / 100.0);
                m.put("reason", e.reason());
            }
            case Order.Exit x -> {
                m.put("type", "EXIT");
                m.put("code", x.code());
                m.put("reason", x.reason().name());
                m.put("detail", x.detail());
            }
            case Order.Adjust a -> {
                m.put("type", "ADJUST");
                m.put("code", a.code());
                m.put("delta", Math.round(a.deltaRatio() * 100) / 100.0);
                m.put("direction", a.type().name());
                m.put("reason", a.reason());
            }
            default -> {}
        }
        return m;
    }

    private Map<String, Object> posToJson(Position p) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", p.code());
        m.put("name", p.name());
        m.put("shares", Math.round(p.shares()));
        m.put("avgCost", Math.round(p.avgCost() * 100) / 100.0);
        m.put("currentPrice", Math.round(p.currentPrice() * 100) / 100.0);
        m.put("returnPct", Math.round(p.returnPct() * 10000) / 10000.0);
        m.put("days", p.holdingDays(date));
        return m;
    }
}
