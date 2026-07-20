package com.jujin.agent.backtest;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 回测绩效指标。
 */
public record BacktestMetrics(
    double totalReturn,         // 累计收益
    double annualizedReturn,    // 年化收益
    double benchmarkReturn,     // 基准累计收益
    double alpha,               // 超额收益
    double sharpe,              // 夏普比率
    double sortino,             // Sortino 比率（下行风险调整）
    double maxDrawdown,         // 最大回撤
    double calmar,              // Calmar 比率 = 年化/最大回撤
    double winRate,             // 胜率（正收益期数/总期数）
    int    totalPeriods,        // 总期数
    int    totalTrades          // 总交易次数
) {
    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("totalReturn", round4(totalReturn));
        m.put("annualizedReturn", round4(annualizedReturn));
        m.put("benchmarkReturn", round4(benchmarkReturn));
        m.put("alpha", round4(alpha));
        m.put("sharpe", round2(sharpe));
        m.put("sortino", round2(sortino));
        m.put("maxDrawdown", round4(maxDrawdown));
        m.put("calmar", round2(calmar));
        m.put("winRate", round3(winRate));
        m.put("totalPeriods", totalPeriods);
        m.put("totalTrades", totalTrades);
        return m;
    }

    private static double round4(double v) { return Math.round(v * 10000) / 10000.0; }
    private static double round3(double v) { return Math.round(v * 1000) / 1000.0; }
    private static double round2(double v) { return Math.round(v * 100) / 100.0; }

    static final BacktestMetrics EMPTY = new BacktestMetrics(0,0,0,0,0,0,0,0,0,0,0);
}
