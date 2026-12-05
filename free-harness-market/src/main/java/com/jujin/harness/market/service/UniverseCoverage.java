package com.jujin.harness.market.service;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 回测宇宙覆盖度 — 告诉调用方"这段回测的 ST/成分过滤有多少是时点正确的"。
 *
 * <p>背景：`UniverseFilter.isStStock` 只拿当前名称，`universe` 也只有当前代码集合；
 * 历史回测因此有幸存者偏差。2026-12 起 `universe_history` 每个交易日记录
 * 代码/名称/ST 状态，但只能从部署日起向前积累——本记录把"覆盖到哪一段"显式暴露，
 * 避免把部分覆盖的回测当成无偏结果。
 */
public record UniverseCoverage(
    Status status,
    LocalDate firstSnapshot,
    LocalDate lastSnapshot,
    String note
) {

    public enum Status {
        /** 快照覆盖整个回测区间：ST/名称按时点；候选集仍来自当前索引（退市股缺口待补）。 */
        COVERED,
        /** 快照只覆盖回测区间后段：前段仍用当前名称，存在幸存者偏差。 */
        PARTIAL,
        /** 没有任何快照：全部按当前名称，幸存者偏差未量化。 */
        NONE,
        /** 服务不可用（单元测试/精简容器），不声称无偏。 */
        UNKNOWN
    }

    public static final UniverseCoverage UNKNOWN = new UniverseCoverage(
        Status.UNKNOWN, null, null, "universe_history 不可用，未评估幸存者偏差");

    public static UniverseCoverage compute(Status status, LocalDate first, LocalDate last,
                                           LocalDate start, LocalDate end) {
        return new UniverseCoverage(status, first, last, noteOf(status, first, last, start, end));
    }

    private static String noteOf(Status status, LocalDate first, LocalDate last,
                                 LocalDate start, LocalDate end) {
        return switch (status) {
            case COVERED -> "universe_history 覆盖 " + start + "→" + end
                + "（首快照 " + first + "，末快照 " + last + "）；ST/名称按时点，候选集仍为当前索引";
            case PARTIAL -> {
                if (first != null && first.isAfter(start))
                    yield "universe_history 自 " + first + " 起，回测前段 "
                        + start + "→" + first.minusDays(1) + " 仍用当前名称，存在幸存者偏差";
                yield "universe_history 末快照 " + last + " 未覆盖回测后段 "
                    + (last != null ? last.plusDays(1) : start) + "→" + end
                    + "，或快照有断档；后段仍用当前名称/成分";
            }
            case NONE -> "无 universe_history 快照，回测使用当前名称/成分，存在幸存者偏差";
            case UNKNOWN -> "universe_history 不可用，未评估幸存者偏差";
        };
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("status", status.name());
        if (firstSnapshot != null) m.put("firstSnapshot", firstSnapshot.toString());
        if (lastSnapshot != null) m.put("lastSnapshot", lastSnapshot.toString());
        m.put("note", note);
        return m;
    }
}
