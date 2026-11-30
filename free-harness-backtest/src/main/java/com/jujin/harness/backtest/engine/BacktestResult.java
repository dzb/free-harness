package com.jujin.harness.backtest.engine;
import com.jujin.harness.backtest.portfolio.DailyRecord;
import com.jujin.harness.backtest.report.BacktestAttribution;
import com.jujin.harness.backtest.report.BacktestMetrics;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 回测完整结果 — 配置 + 逐日记录 + 绩效指标 + 收益归因。
 */
public record BacktestResult(
    BacktestConfig       config,
    String               strategyId,         // 使用的策略id (momentum/value/garp)
    List<DailyRecord>    records,            // 逐日记录
    BacktestMetrics      metrics,            // 汇总指标
    BacktestAttribution  attribution         // 个股盈亏归因
) {
    /** 兼容旧 4 参构造（无归因时为空账本）。 */
    public BacktestResult(BacktestConfig config, String strategyId,
                          List<DailyRecord> records, BacktestMetrics metrics) {
        this(config, strategyId, records, metrics, BacktestAttribution.EMPTY);
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("config", config.toJson());
        m.put("strategyId", strategyId);
        m.put("metrics", metrics.toJson());
        m.put("attribution", attribution.toJson());
        m.put("records", records.stream().map(r -> r.toJson(config.initialCapital())).toList());
        return m;
    }
}
