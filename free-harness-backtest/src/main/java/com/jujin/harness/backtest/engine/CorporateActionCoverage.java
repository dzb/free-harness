package com.jujin.harness.backtest.engine;

import java.util.LinkedHashMap;
import java.util.Map;

/** 回测期间公司行动事件的处理覆盖情况。 */
public record CorporateActionCoverage(
    int appliedEvents,
    int affectedPositions,
    boolean sourceAvailable,
    String note,
    int coveredPositions,
    int emptyPositions,
    int unknownPositions,
    int errorPositions
) {
    public static final CorporateActionCoverage UNKNOWN =
        new CorporateActionCoverage(0, 0, false, "", 0, 0, 0, 0);

    /** 兼容旧 4 参构造。 */
    public CorporateActionCoverage(int appliedEvents, int affectedPositions,
                                   boolean sourceAvailable, String note) {
        this(appliedEvents, affectedPositions, sourceAvailable, note, 0, 0, 0, 0);
    }

    public CorporateActionCoverage {
        note = note == null ? "" : note;
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("appliedEvents", appliedEvents);
        m.put("affectedPositions", affectedPositions);
        m.put("sourceAvailable", sourceAvailable);
        m.put("note", note);
        m.put("coveredPositions", coveredPositions);
        m.put("emptyPositions", emptyPositions);
        m.put("unknownPositions", unknownPositions);
        m.put("errorPositions", errorPositions);
        return m;
    }
}
