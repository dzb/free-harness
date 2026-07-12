package com.jujin.agent.backtest;

import com.jujin.agent.backtest.trade.Order;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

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
    List<Order>    orders              // 当日执行的订单
) {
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
        return m;
    }
}
