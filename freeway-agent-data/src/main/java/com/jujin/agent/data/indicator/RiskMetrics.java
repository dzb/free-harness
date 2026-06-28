package com.jujin.agent.data.indicator;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * Quantitative risk metrics from K-line close prices.
 * VaR, max drawdown, Sharpe ratio, annualized volatility.
 */
public final class RiskMetrics {

    private RiskMetrics() {}

    public record RiskReport(
        double annualVolatility,  // 年化波动率 (%)
        double var95,              // 95% VaR (%)
        double var99,              // 99% VaR (%)
        double maxDrawdown,        // 最大回撤 (%)
        double sharpeRatio,        // 夏普比率
        double avgDailyReturn,     // 日均收益率 (%)
        double positiveDays        // 上涨天数占比 (%)
    ) {}

    /** Compute risk metrics from a list of close prices (most recent last). */
    public static RiskReport compute(List<BigDecimal> closes) {
        if (closes.size() < 20) return new RiskReport(0, 0, 0, 0, 0, 0, 0);

        // Daily returns (%)
        List<Double> returns = new ArrayList<>();
        int upDays = 0;
        for (int i = 1; i < closes.size(); i++) {
            double prev = closes.get(i - 1).doubleValue();
            double curr = closes.get(i).doubleValue();
            if (prev == 0) continue;
            double r = (curr - prev) / prev * 100;
            returns.add(r);
            if (r > 0) upDays++;
        }
        if (returns.isEmpty()) return new RiskReport(0, 0, 0, 0, 0, 0, 0);

        // Average daily return
        double avgReturn = returns.stream().mapToDouble(Double::doubleValue).average().orElse(0);

        // Std dev of daily returns
        double variance = returns.stream()
            .mapToDouble(r -> Math.pow(r - avgReturn, 2)).average().orElse(0);
        double dailyStd = Math.sqrt(variance);

        // Annualized volatility (assuming 252 trading days)
        double annualVol = dailyStd * Math.sqrt(252);

        // VaR from sorted returns
        List<Double> sorted = new ArrayList<>(returns);
        Collections.sort(sorted);
        int idx95 = (int) (sorted.size() * 0.05);
        int idx99 = (int) (sorted.size() * 0.01);
        double var95 = -sorted.get(Math.max(0, idx95));
        double var99 = -sorted.get(Math.max(0, idx99));

        // Max drawdown
        double peak = closes.get(0).doubleValue();
        double maxDD = 0;
        for (var c : closes) {
            double price = c.doubleValue();
            if (price > peak) peak = price;
            double dd = (peak - price) / peak * 100;
            if (dd > maxDD) maxDD = dd;
        }

        // Sharpe ratio (assuming risk-free rate = 2%)
        double dailyRf = 2.0 / 252;
        double sharpe = dailyStd > 0
            ? (avgReturn - dailyRf) / dailyStd * Math.sqrt(252) : 0;

        double positivePct = returns.isEmpty() ? 0 : (double) upDays / returns.size() * 100;

        return new RiskReport(
            round(annualVol), round(var95), round(var99),
            round(maxDD), round(sharpe), round(avgReturn), round(positivePct));
    }

    /** Format risk report as text for LLM context. */
    public static String format(RiskReport r) {
        return String.format("""
            量化风险指标 (基于历史K线):
              年化波动率: %.1f%%
              95%% VaR (日): %.2f%%
              99%% VaR (日): %.2f%%
              最大回撤: %.1f%%
              夏普比率: %.2f
              日均收益率: %.3f%%
              上涨日占比: %.0f%%
            """,
            r.annualVolatility(), r.var95(), r.var99(),
            r.maxDrawdown(), r.sharpeRatio(),
            r.avgDailyReturn(), r.positiveDays());
    }

    private static double round(double v) {
        return new BigDecimal(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }
}
