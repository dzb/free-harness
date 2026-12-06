package com.jujin.harness.backtest.engine;

import java.util.LinkedHashMap;
import java.util.Map;

/** 回测期间公司行动事件的处理覆盖情况。 */
public record CorporateActionCoverage(
    int appliedEvents,
    int affectedPositions,
    boolean sourceAvailable,
    String note
) {
    public static final CorporateActionCoverage UNKNOWN =
        new CorporateActionCoverage(0, 0, false, "");

    public CorporateActionCoverage {
        note = note == null ? "" : note;
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("appliedEvents", appliedEvents);
        m.put("affectedPositions", affectedPositions);
        m.put("sourceAvailable", sourceAvailable);
        m.put("note", note);
        return m;
    }
}
