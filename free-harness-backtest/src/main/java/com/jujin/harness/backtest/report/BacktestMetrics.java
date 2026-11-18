package com.jujin.harness.backtest.report;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 回测绩效指标。
 *
 * <p>两个维度的胜率：
 * <ul>
 *   <li>{@code winRate} — 正收益交易日占比（原定义，保留兼容）</li>
 *   <li>{@code tradeWinRate} — 盈利交易占比（按次，行业标准）</li>
 * </ul>
 */
public record BacktestMetrics(
    double totalReturn,         // 累计收益
    double annualizedReturn,    // 年化收益
    double benchmarkReturn,     // 基准累计收益
    double alpha,               // CAPM-style alpha（beta 为假设值，见 betaAssumed）
    double sharpe,              // 夏普比率
    double sortino,             // Sortino 比率（下行偏差分母含全部交易日 N-1，非仅下行日）
    double maxDrawdown,         // 最大回撤
    double calmar,              // Calmar 比率 = 年化/最大回撤
    double winRate,             // 日胜率（正收益日占比）
    double tradeWinRate,        // 完整清仓胜率（盈利完整退出占比，不含部分调仓）
    int    totalPeriods,        // 总期数
    int    totalTrades          // 订单数（records.orders 累计）——与 tradeWinRate 的清仓口径不同
) {
    /**
     * CAPM alpha 使用的假设 beta（A12：此前硬编码 0.8 但字段名未标注，易被当成实测）。
     * 真实 beta 需回归计算；此处显式暴露假设值，避免误读。
     */
    public static final double BETA_ASSUMED = 0.8;
    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("totalReturn", round4(totalReturn));
        m.put("annualizedReturn", round4(annualizedReturn));
        m.put("benchmarkReturn", round4(benchmarkReturn));
        m.put("alpha", round4(alpha));
        m.put("betaAssumed", BETA_ASSUMED);
        m.put("sharpe", round2(sharpe));
        m.put("sortino", round2(sortino));
        m.put("maxDrawdown", round4(maxDrawdown));
        m.put("calmar", round2(calmar));
        m.put("winRate", round3(winRate));
        m.put("tradeWinRate", round3(tradeWinRate));
        // 显式命名，避免把日胜率/完整清仓胜率误读成组合总胜率。
        m.put("dailyWinRate", round3(winRate));
        m.put("fullExitWinRate", round3(tradeWinRate));
        m.put("activeReturn", round4(totalReturn - benchmarkReturn));
        m.put("totalPeriods", totalPeriods);
        m.put("totalTrades", totalTrades);
        return m;
    }

    /** 指标舍入单源（轮次 2 去重：此前 5 类各写副本）。 */
    public static double round4(double v) { return Math.round(v * 10000) / 10000.0; }
    public static double round3(double v) { return Math.round(v * 1000) / 1000.0; }
    public static double round1(double v) { return Math.round(v * 10) / 10.0; }

    public static double round2(double v) { return Math.round(v * 100) / 100.0; }

    public static final BacktestMetrics EMPTY = new BacktestMetrics(0,0,0,0,0,0,0,0,0,0,0,0);
}
