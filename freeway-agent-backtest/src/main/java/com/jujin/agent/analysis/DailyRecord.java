package com.jujin.agent.analysis;

import com.jujin.agent.analysis.trade.Order;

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
        var m = new LinkedHashMap<String, Object>();
        m.put("date", date.toString());
        m.put("nav", Math.round(nav * 10000) / 10000.0);
        m.put("benchmarkNav", Math.round(benchmarkNav * 10000) / 10000.0);
        m.put("cash", Math.round(cash * 10000) / 10000.0);
        m.put("positionValue", Math.round(positionValue * 10000) / 10000.0);
        m.put("fees", Math.round(fees * 100000) / 100000.0);
        m.put("positionCount", positions.size());
        return m;
    }
}
