package com.jujin.harness.backtest.engine;
import com.jujin.harness.backtest.portfolio.DailyRecord;
import com.jujin.harness.backtest.report.BacktestAttribution;
import com.jujin.harness.backtest.report.BacktestMetrics;
import com.jujin.harness.market.service.FactorCoverage;
import com.jujin.harness.market.service.UniverseCoverage;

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
    BacktestAttribution  attribution,        // 个股盈亏归因
    UniverseCoverage     universeCoverage,   // 宇宙覆盖度（ST/成分时点偏差）
    FactorCoverage       factorCoverage,     // 逐股复权因子覆盖（缺股偏差）
    BacktestOutcome      outcome,            // 实际观察区间/终止原因（截断样本标记）
    CorporateActionCoverage corporateActionCoverage, // 公司行动事件覆盖
    String snapshotBenchmarkCode, // 快照/择时指数；绩效基准见 config.benchmarkCode()
    Map<String, Object> dataAccessMetrics, // 行情访问计数（SQL/行数/缓存）
    Map<String, Object> profilePin // 自定义画像 pin（E5b-2；空/null 不输出）
) {
    /** 兼容旧 4 参构造（无归因/无覆盖度）。 */
    public BacktestResult(BacktestConfig config, String strategyId,
                          List<DailyRecord> records, BacktestMetrics metrics) {
        this(config, strategyId, records, metrics, BacktestAttribution.EMPTY,
            UniverseCoverage.UNKNOWN, FactorCoverage.UNKNOWN, BacktestOutcome.UNKNOWN,
            CorporateActionCoverage.UNKNOWN, null, Map.of(), null);
    }

    /** 兼容旧 5 参构造（无覆盖度）。 */
    public BacktestResult(BacktestConfig config, String strategyId,
                          List<DailyRecord> records, BacktestMetrics metrics,
                          BacktestAttribution attribution) {
        this(config, strategyId, records, metrics, attribution,
            UniverseCoverage.UNKNOWN, FactorCoverage.UNKNOWN, BacktestOutcome.UNKNOWN,
            CorporateActionCoverage.UNKNOWN, null, Map.of(), null);
    }

    /** 兼容 6 参构造（无逐股因子覆盖）。 */
    public BacktestResult(BacktestConfig config, String strategyId,
                          List<DailyRecord> records, BacktestMetrics metrics,
                          BacktestAttribution attribution, UniverseCoverage universeCoverage) {
        this(config, strategyId, records, metrics, attribution, universeCoverage,
            FactorCoverage.UNKNOWN, BacktestOutcome.UNKNOWN,
            CorporateActionCoverage.UNKNOWN, null, Map.of(), null);
    }

    /** 兼容旧 7 参构造（无执行结果元数据）。 */
    public BacktestResult(BacktestConfig config, String strategyId,
                          List<DailyRecord> records, BacktestMetrics metrics,
                          BacktestAttribution attribution, UniverseCoverage universeCoverage,
                          FactorCoverage factorCoverage) {
        this(config, strategyId, records, metrics, attribution, universeCoverage,
            factorCoverage, BacktestOutcome.UNKNOWN, CorporateActionCoverage.UNKNOWN,
            null, Map.of(), null);
    }

    /** 兼容旧 8 参构造（无公司行动覆盖）。 */
    public BacktestResult(BacktestConfig config, String strategyId,
                          List<DailyRecord> records, BacktestMetrics metrics,
                          BacktestAttribution attribution, UniverseCoverage universeCoverage,
                          FactorCoverage factorCoverage, BacktestOutcome outcome) {
        this(config, strategyId, records, metrics, attribution, universeCoverage,
            factorCoverage, outcome, CorporateActionCoverage.UNKNOWN, null, Map.of(), null);
    }

    /** 兼容 9 参构造（无快照指数角色）。 */
    public BacktestResult(BacktestConfig config, String strategyId,
                          List<DailyRecord> records, BacktestMetrics metrics,
                          BacktestAttribution attribution, UniverseCoverage universeCoverage,
                          FactorCoverage factorCoverage, BacktestOutcome outcome,
                          CorporateActionCoverage corporateActionCoverage) {
        this(config, strategyId, records, metrics, attribution, universeCoverage,
            factorCoverage, outcome, corporateActionCoverage, null, Map.of(), null);
    }

    /** 兼容 10 参构造（无数据访问指标）。 */
    public BacktestResult(BacktestConfig config, String strategyId,
                          List<DailyRecord> records, BacktestMetrics metrics,
                          BacktestAttribution attribution, UniverseCoverage universeCoverage,
                          FactorCoverage factorCoverage, BacktestOutcome outcome,
                          CorporateActionCoverage corporateActionCoverage,
                          String snapshotBenchmarkCode) {
        this(config, strategyId, records, metrics, attribution, universeCoverage,
            factorCoverage, outcome, corporateActionCoverage, snapshotBenchmarkCode, Map.of(), null);
    }

    /** 兼容旧 11 参构造（无 profilePin，E5b-2 之前签名）。 */
    public BacktestResult(BacktestConfig config, String strategyId,
                          List<DailyRecord> records, BacktestMetrics metrics,
                          BacktestAttribution attribution, UniverseCoverage universeCoverage,
                          FactorCoverage factorCoverage, BacktestOutcome outcome,
                          CorporateActionCoverage corporateActionCoverage,
                          String snapshotBenchmarkCode, Map<String, Object> dataAccessMetrics) {
        this(config, strategyId, records, metrics, attribution, universeCoverage,
            factorCoverage, outcome, corporateActionCoverage, snapshotBenchmarkCode,
            dataAccessMetrics, null);
    }

    /** 规范化构造：profilePin 深拷贝为不可变快照（空视为 null）。 */
    public BacktestResult {
        profilePin = profilePin == null || profilePin.isEmpty()
            ? null : immutableCopyMap(profilePin);
    }

    /** 附加自定义画像 pin 快照（深拷贝；空/null 等同未设置，不输出 profilePin）。 */
    public BacktestResult withProfilePin(Map<String, Object> pin) {
        if (pin == null || pin.isEmpty()) {
            if (profilePin == null || profilePin.isEmpty()) return this;
            return new BacktestResult(config, strategyId, records, metrics, attribution,
                universeCoverage, factorCoverage, outcome, corporateActionCoverage,
                snapshotBenchmarkCode, dataAccessMetrics, null);
        }
        return new BacktestResult(config, strategyId, records, metrics, attribution,
            universeCoverage, factorCoverage, outcome, corporateActionCoverage,
            snapshotBenchmarkCode, dataAccessMetrics, pin);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> immutableCopyMap(Map<String, Object> src) {
        var out = new LinkedHashMap<String, Object>();
        for (var e : src.entrySet()) out.put(e.getKey(), immutableCopyValue(e.getValue()));
        return java.util.Collections.unmodifiableMap(out);
    }

    private static Object immutableCopyValue(Object v) {
        if (v instanceof Map<?, ?> m) {
            var out = new LinkedHashMap<String, Object>();
            for (var e : m.entrySet()) out.put(String.valueOf(e.getKey()),
                immutableCopyValue(e.getValue()));
            return java.util.Collections.unmodifiableMap(out);
        }
        if (v instanceof Iterable<?> it) {
            var list = new java.util.ArrayList<Object>();
            for (Object o : it) list.add(immutableCopyValue(o));
            return java.util.Collections.unmodifiableList(list);
        }
        return v;
    }

    private static Object mutableCopyValue(Object v) {
        if (v instanceof Map<?, ?> m) {
            var out = new LinkedHashMap<String, Object>();
            for (var e : m.entrySet()) out.put(String.valueOf(e.getKey()),
                mutableCopyValue(e.getValue()));
            return out;
        }
        if (v instanceof Iterable<?> it) {
            var list = new java.util.ArrayList<Object>();
            for (Object o : it) list.add(mutableCopyValue(o));
            return list;
        }
        return v;
    }

    /** 合并额外数据访问/输入覆盖元数据（不覆盖已有行情计数）。 */
    public BacktestResult withDataAccessMetrics(Map<String, Object> extra) {
        var merged = new LinkedHashMap<String, Object>(dataAccessMetrics);
        if (extra != null) merged.putAll(extra);
        return new BacktestResult(config, strategyId, records, metrics, attribution,
            universeCoverage, factorCoverage, outcome, corporateActionCoverage,
            snapshotBenchmarkCode, merged, profilePin);
    }

    /** 附加宇宙覆盖度（引擎不依赖 history store；由 app 层执行后标注）。 */
    public BacktestResult withUniverseCoverage(UniverseCoverage coverage) {
        return new BacktestResult(config, strategyId, records, metrics, attribution,
            coverage != null ? coverage : UniverseCoverage.UNKNOWN, factorCoverage, outcome,
            corporateActionCoverage, snapshotBenchmarkCode, dataAccessMetrics, profilePin);
    }

    /** 附加逐股因子覆盖提示。 */
    public BacktestResult withFactorCoverage(FactorCoverage coverage) {
        return new BacktestResult(config, strategyId, records, metrics, attribution,
            universeCoverage, coverage != null ? coverage : FactorCoverage.UNKNOWN, outcome,
            corporateActionCoverage, snapshotBenchmarkCode, dataAccessMetrics, profilePin);
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("config", config.toJson());
        m.put("strategyId", strategyId);
        m.put("metrics", metrics.toJson());
        m.put("attribution", attribution.toJson());
        m.put("universeCoverage", universeCoverage.toJson());
        m.put("factorCoverage", factorCoverage.toJson());
        m.put("outcome", outcome.toJson());
        m.put("corporateActionCoverage", corporateActionCoverage.toJson());
        var roles = new LinkedHashMap<String, Object>();
        roles.put("snapshot", snapshotBenchmarkCode);
        roles.put("performance", config.benchmarkCode());
        m.put("benchmarkRoles", roles);
        if (!dataAccessMetrics.isEmpty()) m.put("dataAccessMetrics", dataAccessMetrics);
        if (profilePin != null && !profilePin.isEmpty()) {
            m.put("profilePin", mutableCopyValue(profilePin));
        }
        m.put("records", records.stream().map(r -> r.toJson(config.initialCapital())).toList());
        return m;
    }
}
