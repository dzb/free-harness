package com.jujin.agent.backtest;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 回测配置 — 时空边界 + 基准。费率由 {@link Broker} 管理。
 */
public record BacktestConfig(
    LocalDate startDate,
    LocalDate endDate,
    double   initialCapital,
    String   benchmarkCode,
    int      warmupDays
) {
    public static final String DEFAULT_BENCHMARK = "000905";

    public static BacktestConfig standard(LocalDate startDate, LocalDate endDate) {
        return new BacktestConfig(startDate, endDate, 1.0, DEFAULT_BENCHMARK, 0);
    }

    public BacktestConfig {
        if (startDate == null || endDate == null)
            throw new IllegalArgumentException("startDate and endDate required");
        if (startDate.isAfter(endDate))
            throw new IllegalArgumentException("startDate after endDate");
        if (initialCapital <= 0) initialCapital = 1.0;
        if (benchmarkCode == null || benchmarkCode.isBlank())
            benchmarkCode = DEFAULT_BENCHMARK;
        if (warmupDays < 0) warmupDays = 0;
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("startDate", startDate.toString());
        m.put("endDate", endDate.toString());
        m.put("initialCapital", initialCapital);
        m.put("benchmarkCode", benchmarkCode);
        m.put("warmupDays", warmupDays);
        return m;
    }
}
