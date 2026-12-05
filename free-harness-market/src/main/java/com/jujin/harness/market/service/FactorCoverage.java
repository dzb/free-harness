package com.jujin.harness.market.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 回测逐股复权因子覆盖 — 回答“有多少只股票在回测起点前已有因子”。
 *
 * <p>全局首因子日期只能证明“市场里存在因子”，不能证明每只候选股都有；
 * 缺因子的股票会被批量路径剔除或逐股路径跳过，收益/排名因此有偏。这里把
 * expected/covered 和缺失样例显式带进回测结果，而不是只留一条日志。
 */
public record FactorCoverage(
    Status status,
    int expected,
    int covered,
    List<String> missingSample,
    String note
) {
    public enum Status { COMPLETE, PARTIAL, UNKNOWN }

    public static final FactorCoverage UNKNOWN =
        new FactorCoverage(Status.UNKNOWN, 0, 0, List.of(), "未评估逐股因子覆盖");

    public FactorCoverage {
        missingSample = missingSample == null ? List.of() : List.copyOf(missingSample);
    }

    public static FactorCoverage of(int expected, int covered, List<String> missing) {
        if (expected <= 0) return UNKNOWN;
        int missingCount = Math.max(0, expected - covered);
        if (missingCount == 0) {
            return new FactorCoverage(Status.COMPLETE, expected, covered, List.of(),
                "逐股因子覆盖完整（" + covered + "/" + expected + "）");
        }
        return new FactorCoverage(Status.PARTIAL, expected, covered,
            missing == null ? List.of() : missing,
            "逐股因子覆盖不足：缺 " + missingCount + "/" + expected
                + " 只；这些股票在回测中被跳过或剔除");
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("status", status.name());
        m.put("expected", expected);
        m.put("covered", covered);
        m.put("missingSample", missingSample);
        m.put("note", note);
        return m;
    }
}
