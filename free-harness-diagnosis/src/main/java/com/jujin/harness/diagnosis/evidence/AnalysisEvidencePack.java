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
    List<String> flags,
    CrossSectionContext crossSection,
    List<CustomFactorEvidence> customFactors,
    ConditionalBaseline conditionalBaseline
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
        customFactors = customFactors == null ? List.of() : List.copyOf(customFactors);
    }

    /** 兼容无横截面上下文（旧记录/单测）的构造。 */
    public AnalysisEvidencePack(String schemaVersion, String code, String asOf, String style,
                                String snapshotId, Double compositeScore, Double coverage,
                                Map<String, Double> dimensionScores,
                                Map<String, Double> factorContributions,
                                List<String> missingFactors, String analyticsGeneratedAt,
                                List<String> flags) {
        this(schemaVersion, code, asOf, style, snapshotId, compositeScore, coverage,
            dimensionScores, factorContributions, missingFactors, analyticsGeneratedAt, flags, null);
    }

    /** 兼容无自定义因子（旧记录/纯结构测试）的构造。 */
    public AnalysisEvidencePack(String schemaVersion, String code, String asOf, String style,
                                String snapshotId, Double compositeScore, Double coverage,
                                Map<String, Double> dimensionScores,
                                Map<String, Double> factorContributions,
                                List<String> missingFactors, String analyticsGeneratedAt,
                                List<String> flags, CrossSectionContext crossSection) {
        this(schemaVersion, code, asOf, style, snapshotId, compositeScore, coverage,
            dimensionScores, factorContributions, missingFactors, analyticsGeneratedAt, flags,
            crossSection, null);
    }

    /** 兼容无条件基准率（旧记录/单测）的构造。 */
    public AnalysisEvidencePack(String schemaVersion, String code, String asOf, String style,
                                String snapshotId, Double compositeScore, Double coverage,
                                Map<String, Double> dimensionScores,
                                Map<String, Double> factorContributions,
                                List<String> missingFactors, String analyticsGeneratedAt,
                                List<String> flags, CrossSectionContext crossSection,
                                List<CustomFactorEvidence> customFactors) {
        this(schemaVersion, code, asOf, style, snapshotId, compositeScore, coverage,
            dimensionScores, factorContributions, missingFactors, analyticsGeneratedAt, flags,
            crossSection, customFactors, null);
    }

    /** Historical conditional base rate for the current HS300 20d-return quintile. */
    public record ConditionalBaseline(
        String asOf,
        String benchmark,
        String condition,
        Integer horizonDays,
        Integer sessions,
        Integer samples,
        Integer conditionTests,
        Double currentValue,
        Double upRate,
        Double medianForwardReturn,
        Double p25ForwardReturn,
        Double p75ForwardReturn,
        Double unconditionalUpRate,
        Double unconditionalMedianForwardReturn,
        List<String> flags
    ) {
        public ConditionalBaseline {
            asOf = asOf == null ? "" : asOf;
            benchmark = benchmark == null ? "" : benchmark;
            condition = condition == null ? "" : condition;
            flags = flags == null ? List.of() : List.copyOf(flags);
        }

        public String snapshotSeed() {
            return asOf + "|" + benchmark + "|" + condition + "|" + horizonDays + "|" + sessions
                + "|" + samples + "|" + conditionTests + "|" + currentValue + "|" + upRate + "|"
                + medianForwardReturn + "|" + p25ForwardReturn + "|" + p75ForwardReturn + "|"
                + unconditionalUpRate + "|" + unconditionalMedianForwardReturn + "|" + flags;
        }

        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("asOf", asOf); m.put("benchmark", benchmark); m.put("condition", condition);
            if (horizonDays != null) m.put("horizonDays", horizonDays);
            if (sessions != null) m.put("sessions", sessions);
            if (samples != null) m.put("samples", samples);
            if (conditionTests != null) m.put("conditionTests", conditionTests);
            if (currentValue != null) m.put("currentValue", currentValue);
            if (upRate != null) m.put("upRate", upRate);
            if (medianForwardReturn != null) m.put("medianForwardReturn", medianForwardReturn);
            if (p25ForwardReturn != null) m.put("p25ForwardReturn", p25ForwardReturn);
            if (p75ForwardReturn != null) m.put("p75ForwardReturn", p75ForwardReturn);
            if (unconditionalUpRate != null) m.put("unconditionalUpRate", unconditionalUpRate);
            if (unconditionalMedianForwardReturn != null)
                m.put("unconditionalMedianForwardReturn", unconditionalMedianForwardReturn);
            m.put("flags", flags);
            return m;
        }
    }

    /** 同市场/同行业的只读横截面参考（DuckDB 聚合；缺数据时全为 null）。 */
    public record CrossSectionContext(
        String asOf,
        String industry,
        Integer sampleSize,
        Integer industrySampleSize,
        Double return5d,
        Double return20d,
        Double marketPercentile20d,
        Double industryPercentile20d,
        Double marketMedian20d,
        Double marketBreadth20d,
        Double marketDispersion20d,
        Double industryMedian20d,
        Double industryBreadth20d,
        List<String> flags
    ) {
        public CrossSectionContext {
            asOf = asOf == null ? "" : asOf;
            industry = industry == null ? "" : industry;
            flags = flags == null ? List.of() : List.copyOf(flags);
        }

        public String snapshotSeed() {
            return asOf + "|" + industry + "|" + sampleSize + "|" + industrySampleSize + "|"
                + return5d + "|" + return20d + "|" + marketPercentile20d + "|"
                + industryPercentile20d + "|" + marketMedian20d + "|" + marketBreadth20d + "|"
                + marketDispersion20d + "|" + industryMedian20d + "|" + industryBreadth20d + "|" + flags;
        }
    }

    /** 已发布/已校验 Factor DSL 因子在本轮日期、默认参数面板中的值（0–100 normalized score）。 */
    public record CustomFactorEvidence(
        String ref,
        String name,
        String status,
        String sourceHash,
        Double value,
        Double percentile,
        String panelDate
    ) {
        public CustomFactorEvidence {
            ref = ref == null ? "" : ref;
            name = name == null ? "" : name;
            status = status == null ? "" : status;
            sourceHash = sourceHash == null ? "" : sourceHash;
            panelDate = panelDate == null ? "" : panelDate;
        }

        public String snapshotSeed() {
            return ref + "|" + name + "|" + status + "|" + sourceHash + "|" + value + "|"
                + percentile + "|" + panelDate;
        }
    }

    /** True only when numeric evidence exists; an unavailable pack keeps its hash for tracing, not as support. */
    public boolean hasUsableEvidence() {
        return compositeScore != null && Double.isFinite(compositeScore);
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
        if (crossSection != null) {
            var c = crossSection;
            sb.append("横截面参考(asOf=").append(c.asOf()).append("): ");
            sb.append("20日收益=").append(pct(c.return20d()));
            if (c.marketPercentile20d() != null)
                sb.append(" | 全市场分位=").append(fmt(c.marketPercentile20d()));
            if (c.industry() != null && !c.industry().isBlank())
                sb.append(" | 行业=").append(c.industry())
                  .append(" 分位=").append(c.industryPercentile20d() == null ? "-" : fmt(c.industryPercentile20d()))
                  .append("(n=").append(c.industrySampleSize() == null ? "-" : c.industrySampleSize()).append(")");
            if (c.marketMedian20d() != null) {
                sb.append("\n市态: 20日收益中位=").append(pct(c.marketMedian20d()))
                  .append(" | 上涨占比=").append(pct(c.marketBreadth20d()))
                  .append(" | P90-P10=").append(pct(c.marketDispersion20d()))
                  .append(" | 样本=").append(c.sampleSize() == null ? "-" : c.sampleSize());
            }
            if (!c.flags().isEmpty()) sb.append("\n横截面标记: ").append(String.join(", ", c.flags()));
            sb.append('\n');
        }
        if (!customFactors.isEmpty()) {
            sb.append("自定义因子(默认参数面板, 0-100): ");
            boolean first = true;
            for (var c : customFactors) {
                if (!first) sb.append(" | ");
                first = false;
                sb.append(c.ref()).append("=").append(c.value() == null ? "-" : fmt(c.value()));
                if (c.percentile() != null) sb.append("(分位").append(fmt(c.percentile())).append(")");
                if (c.name() != null && !c.name().isBlank()) sb.append(" ").append(c.name());
            }
            sb.append('\n');
        }
        if (conditionalBaseline != null) {
            var b = conditionalBaseline;
            sb.append("历史条件基准(").append(b.benchmark()).append(" ").append(b.condition())
              .append(", horizon=").append(b.horizonDays()).append("d): 样本=").append(b.samples())
              .append(" | 上涨概率=").append(b.upRate() == null ? "-" : pct(b.upRate()))
              .append(" | 前瞻收益中位=").append(pct(b.medianForwardReturn()))
              .append(" | P25=").append(pct(b.p25ForwardReturn()))
              .append(" | P75=").append(pct(b.p75ForwardReturn()))
              .append(" | 无条件下上涨概率=").append(pct(b.unconditionalUpRate()))
              .append(" | 无条件中位=").append(pct(b.unconditionalMedianForwardReturn()));
            if (b.flags() != null && !b.flags().isEmpty())
                sb.append("\n基准率标记: ").append(String.join(", ", b.flags()));
            sb.append('\n');
        }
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
        if (crossSection != null) {
            var c = new LinkedHashMap<String, Object>();
            c.put("asOf", crossSection.asOf());
            c.put("industry", crossSection.industry());
            if (crossSection.sampleSize() != null) c.put("sampleSize", crossSection.sampleSize());
            if (crossSection.industrySampleSize() != null) c.put("industrySampleSize", crossSection.industrySampleSize());
            if (crossSection.return5d() != null) c.put("return5d", crossSection.return5d());
            if (crossSection.return20d() != null) c.put("return20d", crossSection.return20d());
            if (crossSection.marketPercentile20d() != null) c.put("marketPercentile20d", crossSection.marketPercentile20d());
            if (crossSection.industryPercentile20d() != null) c.put("industryPercentile20d", crossSection.industryPercentile20d());
            if (crossSection.marketMedian20d() != null) c.put("marketMedian20d", crossSection.marketMedian20d());
            if (crossSection.marketBreadth20d() != null) c.put("marketBreadth20d", crossSection.marketBreadth20d());
            if (crossSection.marketDispersion20d() != null) c.put("marketDispersion20d", crossSection.marketDispersion20d());
            if (crossSection.industryMedian20d() != null) c.put("industryMedian20d", crossSection.industryMedian20d());
            if (crossSection.industryBreadth20d() != null) c.put("industryBreadth20d", crossSection.industryBreadth20d());
            c.put("flags", crossSection.flags());
            m.put("crossSection", c);
        }
        if (!customFactors.isEmpty()) {
            var list = new ArrayList<Map<String, Object>>();
            for (var cf : customFactors) {
                var cm = new LinkedHashMap<String, Object>();
                cm.put("ref", cf.ref());
                cm.put("name", cf.name());
                cm.put("status", cf.status());
                cm.put("sourceHash", cf.sourceHash());
                if (cf.value() != null) cm.put("value", cf.value());
                if (cf.percentile() != null) cm.put("percentile", cf.percentile());
                cm.put("panelDate", cf.panelDate());
                list.add(cm);
            }
            m.put("customFactors", list);
        }
        if (conditionalBaseline != null) m.put("conditionalBaseline", conditionalBaseline.toJson());
        return m;
    }


    /** Bounded prompt text: deterministic prefix plus an explicit truncation marker. */
    public String promptText(int maxChars) {
        String full = promptText();
        if (maxChars <= 0 || full.length() <= maxChars) return full;
        String marker = "\n…(证据文本已截断，原长 " + full.length() + " 字符)";
        if (maxChars <= marker.length()) return full.substring(0, maxChars);
        int budget = Math.max(0, maxChars - marker.length());
        String cut = full.substring(0, budget);
        int newline = cut.lastIndexOf('\n');
        if (newline > budget / 2) cut = cut.substring(0, newline);
        return cut + marker;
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
            readStrings(m.getArray("flags")),
            readCrossSection(m.getObject("crossSection")),
            readCustomFactors(m.getArray("customFactors")),
            readConditionalBaseline(m.getObject("conditionalBaseline")));
    }

    private static ConditionalBaseline readConditionalBaseline(JsonObject b) {
        if (b == null) return null;
        return new ConditionalBaseline(b.getString("asOf"), b.getString("benchmark"),
            b.getString("condition"), b.getInt("horizonDays"), b.getInt("sessions"),
            b.getInt("samples"), b.getInt("conditionTests"), b.getDouble("currentValue"),
            b.getDouble("upRate"), b.getDouble("medianForwardReturn"),
            b.getDouble("p25ForwardReturn"), b.getDouble("p75ForwardReturn"),
            b.getDouble("unconditionalUpRate"), b.getDouble("unconditionalMedianForwardReturn"),
            readStrings(b.getArray("flags")));
    }

    private static List<CustomFactorEvidence> readCustomFactors(com.jujin.freeway.commons.json.JsonArray a) {
        if (a == null || a.size() == 0) return List.of();
        var out = new ArrayList<CustomFactorEvidence>();
        for (int i = 0; i < a.size(); i++) {
            JsonObject c = a.getObject(i);
            if (c == null) continue;
            out.add(new CustomFactorEvidence(c.getString("ref"), c.getString("name"),
                c.getString("status"), c.getString("sourceHash"), c.getDouble("value"),
                c.getDouble("percentile"), c.getString("panelDate")));
        }
        return out;
    }

    private static CrossSectionContext readCrossSection(JsonObject c) {
        if (c == null) return null;
        return new CrossSectionContext(c.getString("asOf"), c.getString("industry"),
            c.getInt("sampleSize"), c.getInt("industrySampleSize"),
            c.getDouble("return5d"), c.getDouble("return20d"),
            c.getDouble("marketPercentile20d"), c.getDouble("industryPercentile20d"),
            c.getDouble("marketMedian20d"), c.getDouble("marketBreadth20d"),
            c.getDouble("marketDispersion20d"), c.getDouble("industryMedian20d"),
            c.getDouble("industryBreadth20d"), readStrings(c.getArray("flags")));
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

    private static String pct(Double v) {
        if (v == null || Double.isNaN(v) || Double.isInfinite(v)) return "-";
        return String.format(java.util.Locale.ROOT, "%+.2f%%", v * 100.0);
    }

    private static String signed(Double v) {
        if (v == null || Double.isNaN(v) || Double.isInfinite(v)) return "-";
        return String.format(java.util.Locale.ROOT, "%+.2f", v);
    }
}
