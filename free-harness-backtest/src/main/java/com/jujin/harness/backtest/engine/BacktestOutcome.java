package com.jujin.harness.backtest.engine;

import com.jujin.harness.backtest.execution.Position;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 回测实际执行范围与终止结果。
 *
 * <p>请求区间不等于实际观察区间：风控可能在区间中途停止回测。绩效必须按
 * {@code observedStart..observedEnd} 计算，截断样本也不能与全期样本直接排名。
 * 该对象同时暴露停止原因与停止时仍持有的仓位，避免只看到"completed"标签。
 */
public record BacktestOutcome(
    LocalDate       requestedStart,
    LocalDate       requestedEnd,
    LocalDate       observedStart,
    LocalDate       observedEnd,
    int             requestedTradingDays,
    int             observedTradingDays,
    boolean         completed,
    String          stopReason,
    List<Position>  openPositionsAtStop,
    String          postStopAssumption
) {

    /** 未执行（无交易日/兼容旧构造）时的占位结果。 */
    public static final BacktestOutcome UNKNOWN = new BacktestOutcome(
        null, null, null, null, 0, 0, true, "", List.of(), "");

    public BacktestOutcome {
        openPositionsAtStop = openPositionsAtStop == null
            ? List.of() : List.copyOf(openPositionsAtStop);
        stopReason = stopReason == null ? "" : stopReason;
        postStopAssumption = postStopAssumption == null ? "" : postStopAssumption;
    }

    public boolean truncated() { return !completed; }

    public double completionRatio() {
        if (requestedTradingDays <= 0) return completed ? 1.0 : 0.0;
        return Math.min(1.0, (double) observedTradingDays / requestedTradingDays);
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("requestedStart", requestedStart != null ? requestedStart.toString() : null);
        m.put("requestedEnd", requestedEnd != null ? requestedEnd.toString() : null);
        m.put("observedStart", observedStart != null ? observedStart.toString() : null);
        m.put("observedEnd", observedEnd != null ? observedEnd.toString() : null);
        m.put("requestedTradingDays", requestedTradingDays);
        m.put("observedTradingDays", observedTradingDays);
        m.put("completionRatio", Math.round(completionRatio() * 10000) / 10000.0);
        m.put("completed", completed);
        m.put("truncated", truncated());
        m.put("stopReason", stopReason);
        m.put("postStopAssumption", postStopAssumption);
        m.put("openPositionsAtStop", openPositionsAtStop.stream().map(p -> {
            var pm = new LinkedHashMap<String, Object>();
            pm.put("code", p.code());
            pm.put("name", p.name());
            pm.put("shares", Math.round(p.shares()));
            pm.put("avgCost", Math.round(p.avgCost() * 100) / 100.0);
            pm.put("currentPrice", Math.round(p.currentPrice() * 100) / 100.0);
            return pm;
        }).toList());
        return m;
    }
}
