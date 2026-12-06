package com.jujin.harness.backtest.engine;

import com.jujin.harness.market.IndexCode;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 回测配置 — 时空边界 + 基准。费率由 {@link Broker} 管理。
 * <p>基准必须为带前缀的指数代码（如 {@code SH000905}），裸码经 {@link IndexCode#normalize}
 * 显式映射到指数命名空间 — 与个股 K 线彻底隔离。
 */
public record BacktestConfig(
    LocalDate startDate,
    LocalDate endDate,
    double   initialCapital,
    String   benchmarkCode,
    int      warmupDays,
    double   maxDrawdownPct   // 0=关闭回撤停止；默认 0.50
) {
    public static final String DEFAULT_BENCHMARK = IndexCode.DEFAULT_BENCHMARK;
    public static final double DEFAULT_MAX_DRAWDOWN_PCT = 0.50;

    /** 兼容旧 5 参构造：默认 50% 回撤停止。 */
    public BacktestConfig(LocalDate startDate, LocalDate endDate, double initialCapital,
                          String benchmarkCode, int warmupDays) {
        this(startDate, endDate, initialCapital, benchmarkCode, warmupDays,
            DEFAULT_MAX_DRAWDOWN_PCT);
    }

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
        else
            benchmarkCode = IndexCode.normalize(benchmarkCode); // 裸码 → 指数命名空间
        if (warmupDays < 0) warmupDays = 0;
        if (maxDrawdownPct < 0) maxDrawdownPct = 0;
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("startDate", startDate.toString());
        m.put("endDate", endDate.toString());
        m.put("initialCapital", initialCapital);
        m.put("benchmarkCode", benchmarkCode);
        m.put("warmupDays", warmupDays);
        m.put("maxDrawdownPct", maxDrawdownPct);
        return m;
    }
}
