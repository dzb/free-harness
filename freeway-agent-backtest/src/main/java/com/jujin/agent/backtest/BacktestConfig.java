package com.jujin.agent.backtest;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 回测配置 — 时空边界 + 费用参数。
 */
public record BacktestConfig(
    LocalDate startDate,
    LocalDate endDate,
    double   initialCapital,     // 初始资金（默认 1.0 = 归一化）
    double   stampTax,           // 印花税
    double   commission,         // 佣金率
    double   slippage,           // 滑点
    String   benchmarkCode       // 基准代码
) {
    public static final double DEFAULT_STAMP_TAX = 0.001;
    public static final double DEFAULT_COMMISSION = 0.00025;
    public static final double DEFAULT_SLIPPAGE = 0.001;
    public static final String DEFAULT_BENCHMARK = "000905"; // 中证500

    public static BacktestConfig standard(LocalDate startDate, LocalDate endDate) {
        return new BacktestConfig(startDate, endDate, 1.0,
            DEFAULT_STAMP_TAX, DEFAULT_COMMISSION, DEFAULT_SLIPPAGE,
            DEFAULT_BENCHMARK);
    }

    public BacktestConfig {
        if (startDate == null || endDate == null)
            throw new IllegalArgumentException("startDate and endDate required");
        if (startDate.isAfter(endDate))
            throw new IllegalArgumentException("startDate after endDate: " + startDate + " > " + endDate);
        if (initialCapital <= 0) initialCapital = 1.0;
        if (commission < 0) commission = DEFAULT_COMMISSION;
        if (slippage < 0) slippage = DEFAULT_SLIPPAGE;
        if (benchmarkCode == null || benchmarkCode.isBlank())
            benchmarkCode = DEFAULT_BENCHMARK;
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("startDate", startDate.toString());
        m.put("endDate", endDate.toString());
        m.put("initialCapital", initialCapital);
        m.put("stampTax", stampTax);
        m.put("commission", commission);
        m.put("slippage", slippage);
        m.put("benchmarkCode", benchmarkCode);
        return m;
    }
}
