package com.jujin.harness.diagnosis.evidence;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 诊断用的确定性量化证据包。
 *
 * <p>宿主在调用 LLM 前计算并固定：分数、维度、因子贡献、覆盖率、缺失项、
 * 数据快照与质量标记。LLM 只解释这些证据，不得重新计算或补造数值。
 *
 * <p>该类型只依赖 JDK/freeway-commons，供 diagnosis 与 app 两层共享。
 */
public record AnalysisEvidencePack(
    String schemaVersion,
    String code,
    String asOf,
    String style,
    String snapshotId,
    Double compositeScore,
    Double coverage,
    Map<String, Double> dimensionScores,
    Map<String, Double> factorContributions,
    List<String> missingFactors,
    String analyticsGeneratedAt,
    List<String> flags
) {
    public static final String SCHEMA_VERSION = "analysis-evidence-v1";

    public AnalysisEvidencePack {
        schemaVersion = schemaVersion == null || schemaVersion.isBlank()
            ? SCHEMA_VERSION : schemaVersion;
        dimensionScores = dimensionScores == null ? Map.of() : Map.copyOf(dimensionScores);
        factorContributions = factorContributions == null ? Map.of() : Map.copyOf(factorContributions);
        missingFactors = missingFactors == null ? List.of() : List.copyOf(missingFactors);
        flags = flags == null ? List.of() : List.copyOf(flags);
        code = code == null ? "" : code;
        asOf = asOf == null ? "" : asOf;
        style = style == null ? "" : style;
        snapshotId = snapshotId == null ? "" : snapshotId;
        analyticsGeneratedAt = analyticsGeneratedAt == null ? "" : analyticsGeneratedAt;
    }

    /** 无评分时的可用空包；用 flags 明示原因，不能静默冒充完整证据。 */
    public static AnalysisEvidencePack unavailable(String code, String asOf, String style,
                                                   List<String> flags) {
        return new AnalysisEvidencePack(SCHEMA_VERSION, code, asOf, style, "", null, null,
            Map.of(), Map.of(), List.of(), "", flags == null ? List.of() : flags);
    }

    /** 供 PM prompt 使用的紧凑文本；数值是宿主证据，不是模型可自行重算的输入。 */
    public String promptText() {
        var sb = new StringBuilder();
        sb.append("asOf=").append(asOf).append(" | 风格=").append(style)
            .append(" | 综合分=").append(compositeScore == null ? "不可用" : fmt(compositeScore));
        if (coverage != null) sb.append(" | 覆盖率=").append(fmt(coverage * 100)).append("%");
        if (!snapshotId.isBlank()) sb.append(" | snapshot=").append(snapshotId);
        if (!analyticsGeneratedAt.isBlank()) sb.append(" | analytics生成于=").append(analyticsGeneratedAt);
        sb.append('\n');
        if (!dimensionScores.isEmpty()) {
            sb.append("维度分: ");
            boolean first = true;
            for (var e : dimensionScores.entrySet()) {
                if (!first) sb.append(" | ");
                first = false;
                sb.append(e.getKey()).append('=').append(e.getValue() == null ? "-" : fmt(e.getValue()));
            }
            sb.append('\n');
        }
        var top = new ArrayList<>(factorContributions.entrySet());
        top.sort(Comparator.comparingDouble((Map.Entry<String, Double> e) ->
            Math.abs(e.getValue() == null ? 0 : e.getValue())).reversed());
        if (!top.isEmpty()) {
            sb.append("主要因子贡献(按绝对值): ");
            int n = Math.min(8, top.size());
            for (int i = 0; i < n; i++) {
                if (i > 0) sb.append(" | ");
                var e = top.get(i);
                sb.append(e.getKey()).append(' ').append(signed(e.getValue()));
            }
            if (top.size() > n) sb.append(" | …(").append(top.size()).append("项)");
            sb.append('\n');
        }
        if (!missingFactors.isEmpty()) sb.append("缺失因子: ").append(String.join(", ", missingFactors)).append('\n');
        if (!flags.isEmpty()) sb.append("证据质量标记: ").append(String.join(", ", flags)).append('\n');
        sb.append("规则: 以上为本轮固定证据，不是最终结论；引用时保留数值，不得自行重算或补造未列出的因子。");
        return sb.toString();
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("schemaVersion", schemaVersion);
        m.put("code", code);
        m.put("asOf", asOf);
        m.put("style", style);
        m.put("snapshotId", snapshotId);
        if (compositeScore != null) m.put("compositeScore", compositeScore);
        if (coverage != null) m.put("coverage", coverage);
        m.put("dimensionScores", dimensionScores);
        m.put("factorContributions", factorContributions);
        m.put("missingFactors", missingFactors);
        if (!analyticsGeneratedAt.isBlank()) m.put("analyticsGeneratedAt", analyticsGeneratedAt);
        m.put("flags", flags);
        return m;
    }

    public String toJsonString() { return JsonUtils.toJson(toJson()); }

    /** 从历史条目恢复；脏/缺失 JSON 返回 null（老记录没有证据包）。 */
    public static AnalysisEvidencePack fromJsonString(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return fromJson(JsonUtils.parseObject(json));
        } catch (Exception e) {
            return null;
        }
    }

    public static AnalysisEvidencePack fromJson(JsonObject m) {
        if (m == null) return null;
        String v = m.getString("schemaVersion");
        if (v == null || v.isBlank()) return null;
        return new AnalysisEvidencePack(
            v, m.getString("code"), m.getString("asOf"), m.getString("style"),
            m.getString("snapshotId"), m.getDouble("compositeScore"), m.getDouble("coverage"),
            readMap(m.getObject("dimensionScores")),
            readMap(m.getObject("factorContributions")),
            readStrings(m.getArray("missingFactors")),
            m.getString("analyticsGeneratedAt"),
            readStrings(m.getArray("flags")));
    }

    private static Map<String, Double> readMap(JsonObject o) {
        var out = new LinkedHashMap<String, Double>();
        if (o == null) return out;
        for (String k : o.keySet()) {
            Double d = o.getDouble(k);
            if (d != null) out.put(k, d);
        }
        return out;
    }

    private static List<String> readStrings(com.jujin.freeway.commons.json.JsonArray a) {
        var out = new ArrayList<String>();
        if (a == null) return out;
        for (int i = 0; i < a.size(); i++) {
            String s = a.getString(i);
            if (s != null) out.add(s);
        }
        return out;
    }

    private static String fmt(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "-";
        return String.format(java.util.Locale.ROOT, "%.2f", v);
    }

    private static String signed(Double v) {
        if (v == null || Double.isNaN(v) || Double.isInfinite(v)) return "-";
        return String.format(java.util.Locale.ROOT, "%+.2f", v);
    }
}
