package com.jujin.harness.factor.dsl;

import com.jujin.freeway.commons.json.JsonUtils;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 因子 DSL 校验服务：解析/静态检查 → 样本求值 → 覆盖率和分布。
 *
 * <p>只在宿主求值白名单 AST；缺失字段返回 null（不伪造）。draft 校验覆盖率达标后
 * 标记 validated（不自动发布）。
 */
public final class FactorDslValidationService {

    public static final int MAX_CODES = 50;
    public static final int MAX_TRADING_DAYS = 250;
    public static final int MAX_ROWS = 50_000;
    public static final int DEFAULT_ROWS = 20_000;
    public static final double MIN_VALIDATE_COVERAGE = 0.6;

    private final FactorDslRegistry registry;
    private final FactorDataProvider provider;

    public FactorDslValidationService(FactorDslRegistry registry, FactorDataProvider provider) {
        this.registry = registry;
        this.provider = provider;
    }

    /**
     * Write-side validation for a saved DRAFT: run the normal sample validation and,
     * only if it is valid and coverage reaches MIN_VALIDATE_COVERAGE, promote to
     * VALIDATED with a validationId. factor_validate stays read-only.
     */
    public Map<String, Object> validateAndMark(String factorId, Map<String, ?> params,
                                               String start, String end, List<String> codes,
                                               String universe, Integer maxRows) {
        var artifact = registry.resolve(factorId);
        if (artifact == null) return error("INVALID_ARGUMENT", "因子不存在: " + factorId);
        if (artifact.status() != DslStatus.DRAFT) {
            return error("INVALID_ARGUMENT", "只有 draft 可校验并晋升，当前: "
                + artifact.status().wire());
        }
        var report = validate(null, "custom:" + artifact.id() + "@" + artifact.version(),
            params, start, end, codes, universe, maxRows);
        if (!Boolean.TRUE.equals(report.get("valid"))) return report;
        double coverage = 0;
        if (report.get("summary") instanceof Map<?, ?> summary
                && summary.get("coverage") instanceof Number n) {
            coverage = n.doubleValue();
        }
        if (coverage < MIN_VALIDATE_COVERAGE) {
            var rejected = new LinkedHashMap<String, Object>();
            rejected.put("ok", false);
            rejected.put("valid", false);
            rejected.put("report", report);
            rejected.put("error", Map.of("code", "LOW_COVERAGE",
                "message", "覆盖率 " + Math.round(coverage * 100)
                    + "% 低于 " + Math.round(MIN_VALIDATE_COVERAGE * 100)
                    + "%，未标记 validated"));
            return rejected;
        }
        // Content-addressed id: same inputs+report is idempotent, and the report is
        // durable before the state transition (no promotion without audit evidence).
        String material = artifact.id() + "@" + artifact.version() + "|" + artifact.sourceHash()
            + "|" + artifact.dslVersion() + "|" + artifact.fieldRegistry() + "|"
            + JsonUtils.toJson(new TreeMap<>(params == null ? Map.of() : params))
            + "|" + start + "|" + end + "|" + (codes == null ? "" : String.join(",", codes))
            + "|" + universe + "|" + maxRows + "|" + JsonUtils.toJson(report);
        String rawHash = FactorDslRegistry.hash(material);
        String validationId = "v-" + rawHash.substring("sha256:".length(),
            "sha256:".length() + 32);
        var stored = new LinkedHashMap<String, Object>(report);
        stored.put("validationId", validationId);
        stored.put("factorRef", "custom:" + artifact.id() + "@" + artifact.version());
        stored.put("status", DslStatus.VALIDATED.wire());
        try {
            registry.saveValidationReport(validationId, stored);
        } catch (java.io.IOException e) {
            return error("STORE_ERROR", "校验报告写入失败: " + e.getMessage());
        }
        var result = registry.markValidated(artifact.id(), artifact.version(), validationId);
        if (!result.ok()) return error(result.code(), result.message());
        report.put("validationId", validationId);
        report.put("status", result.artifact().status().wire());
        return report;
    }

    /** 返回协议报告（ok/valid/... 或 ok:false error）。 */
    public Map<String, Object> validate(String source, String factorId,
                                        Map<String, ?> params,
                                        String start, String end,
                                        List<String> codes, String universe, Integer maxRows) {
        return validate(source, factorId, params, start, end, codes, universe, maxRows, List.of());
    }

    /** Same report, optionally plus research evidence (RankIC/5-bucket/turnover) for horizons. */
    public Map<String, Object> validate(String source, String factorId,
                                        Map<String, ?> params,
                                        String start, String end,
                                        List<String> codes, String universe, Integer maxRows,
                                        List<Integer> researchHorizons) {
        boolean hasSource = source != null && !source.isBlank();
        boolean hasId = factorId != null && !factorId.isBlank();
        if (hasSource == hasId) {
            return error("INVALID_ARGUMENT", "source 与 factorId 恰好提供一个");
        }
        DslArtifact artifact = null;
        String src;
        if (hasId) {
            artifact = registry.resolve(factorId);
            if (artifact == null) return error("INVALID_ARGUMENT", "因子不存在: " + factorId);
            if (artifact.status() == DslStatus.DELETED || artifact.status() == DslStatus.RETIRED
                || artifact.status() == DslStatus.PURGED) {
                return error("INVALID_ARGUMENT",
                    "因子已清理/退役，不能校验: " + artifact.status().wire());
            }
            src = artifact.source();
        } else src = source;

        FactorAst.ParsedFactor parsed;
        try {
            parsed = FactorDslParser.parse(src);
        } catch (FactorAst.DslException e) {
            return error(e.code, e.getMessage());
        }
        var check = FactorDslChecker.check(parsed);
        if (!check.ok()) {
            var e = check.errors().get(0);
            return error(e.code(), e.message());
        }
        String sourceHash = FactorDslRegistry.hash(
            src.replace("\r\n", "\n").replace('\r', '\n'));

        LocalDate s, eDate;
        try {
            s = LocalDate.parse(start);
            eDate = LocalDate.parse(end);
        } catch (RuntimeException ex) {
            return error("INVALID_DATE_RANGE", "start/end 需要 YYYY-MM-DD");
        }
        if (eDate.isBefore(s) || eDate.isAfter(
                com.jujin.harness.market.TimeUtils.nowCn())) {
            return error("INVALID_DATE_RANGE", "日期范围非法或 end 晚于今天");
        }
        var horizons = researchHorizons == null ? List.<Integer>of()
            : researchHorizons.stream().filter(java.util.Objects::nonNull).distinct().sorted().toList();
        for (int h : horizons) {
            if (h < 1 || h > 120) {
                return error("INVALID_ARGUMENT", "research horizons 需在 1..120 个交易日");
            }
        }
        if (universe != null && !universe.isBlank() && !universe.equalsIgnoreCase("CN")) {
            return error("INVALID_ARGUMENT", "v1 只支持 universe=CN");
        }
        if (params != null) {
            var declared = new java.util.HashSet<String>();
            for (var p : parsed.params()) declared.add(p.name());
            for (var k : params.keySet()) {
                if (!declared.contains(k)) {
                    return error("UNKNOWN_PARAM", "未知参数: " + k);
                }
            }
        }
        var resolvedParams = resolveParams(parsed, params);
        if (resolvedParams == null) {
            return error("TYPE_ERROR", "params 类型与声明不兼容");
        }
        for (var p : parsed.params()) {
            Double v = resolvedParams.get(p.name());
            if (v == null) continue;
            if (p.hasRange() && (v < p.min() || v > p.max())) {
                return error("PARAM_OUT_OF_RANGE",
                    "参数 $" + p.name() + " 越界（允许 [" + p.min() + "," + p.max() + "]）");
            }
            if (p.type().equals("int") && v != Math.rint(v)) {
                return error("PARAM_OUT_OF_RANGE", "参数 $" + p.name() + " 必须是整数");
            }
        }
        for (String wp : check.windowParams()) {
            Double v = resolvedParams.get(wp);
            if (v == null || v != Math.rint(v) || v < 1 || v > 250) {
                return error("PARAM_OUT_OF_RANGE", "窗口参数 $" + wp + " 实际值需为 1..250 的整数");
            }
        }

        provider.beginRange(start, end);
        provider.setLookbackDays(Math.min(900, Math.max(30, Math.max(FactorDslChecker.effectiveMaxWindow(parsed, resolvedParams), parsed.minHistory() == null ? 0 : parsed.minHistory()) * 2 + 30)));
        List<String> useCodes = codes != null && !codes.isEmpty()
            ? codes.stream().distinct().limit(MAX_CODES).toList()
            : provider.universeCodes(MAX_CODES);
        if (useCodes.isEmpty()) {
            return noData(sourceHash, "样本区间没有可用标的");
        }
        provider.prefetch(useCodes);
        List<String> dates = provider.tradingDates(start, end);
        if (dates.size() > MAX_TRADING_DAYS) {
            return error("INVALID_DATE_RANGE", "start/end 最多跨 250 个交易日");
        }
        var warnings = new ArrayList<Map<String, Object>>();
        var validCodes = new ArrayList<String>();
        var unknown = new ArrayList<String>();
        for (String c : useCodes) {
            if (provider.hasData(c, start, end)) validCodes.add(c);
            else unknown.add(c);
        }
        if (!unknown.isEmpty()) {
            warnings.add(Map.of("code", "UNKNOWN_CODE",
                "message", "样本区间无数据/未知代码: " + String.join(",", unknown)));
        }
        if (validCodes.isEmpty()) {
            return noData(sourceHash, "样本区间没有可用标的");
        }
        var evaluator = new FactorDslEvaluator(provider);
        var values = evaluator.evaluate(parsed, resolvedParams, validCodes, dates);

        int rowSlots = dates.size() * validCodes.size();
        int nonNull = values.values().stream().mapToInt(Map::size).sum();
        int rowsLimit = maxRows == null ? DEFAULT_ROWS : Math.max(1,
            Math.min(MAX_ROWS, maxRows));
        var flat = new ArrayList<Map.Entry<Double, String[]>>();
        var all = new ArrayList<Double>();
        for (var de : values.entrySet()) {
            for (var ce : de.getValue().entrySet()) {
                all.add(ce.getValue());
                flat.add(Map.entry(ce.getValue(), new String[]{ce.getKey(), de.getKey()}));
            }
        }
        if (all.isEmpty()) {
            return noData(sourceHash, "样本区间没有可用行情");
        }
        double coverage = rowSlots == 0 ? 0 : (double) nonNull / rowSlots;
        var report = new LinkedHashMap<String, Object>();
        report.put("ok", true);
        report.put("valid", true);
        report.put("sourceHash", sourceHash);
        var ast = new LinkedHashMap<String, Object>();
        ast.put("nodes", countNodes(parsed.value()));
        ast.put("depth", depth(parsed.value()));
        ast.put("maxWindow", check.maxWindow());
        ast.put("minHistory", check.minHistory());
        report.put("ast", ast);
        var summary = new LinkedHashMap<String, Object>();
        summary.put("codes", validCodes.size());
        summary.put("dates", dates.size());
        summary.put("rows", nonNull);
        summary.put("coverage", round(coverage));
        summary.put("nulls", Math.max(0, rowSlots - nonNull));
        summary.put("minHistory", check.minHistory());
        summary.put("normalize", parsed.normalize());
        report.put("summary", summary);
        report.put("stats", stats(all));
        report.put("evidence", evidence(values, dates, validCodes.size(), coverage));
        if (!horizons.isEmpty()) {
            report.put("research", researchEvidence(provider, values, dates, validCodes,
                s, eDate, horizons));
        }
        flat.sort(Comparator.comparing((Map.Entry<Double, String[]> x) -> x.getValue()[1])
            .thenComparing(x -> x.getValue()[0]));
        var preview = new ArrayList<Map<String, Object>>();
        int previewCount = Math.min(20, rowsLimit);
        for (int i = 0; i < Math.min(previewCount, flat.size()); i++) {
            var en = flat.get(i);
            preview.add(Map.of("code", en.getValue()[0], "date", en.getValue()[1],
                "value", round(en.getKey())));
        }
        report.put("preview", preview);
        if (flat.size() > rowsLimit) {
            warnings.add(Map.of("code", "ROW_LIMIT",
                "message", "输出行数超过 maxRows=" + rowsLimit + "（统计基于全部有效行）"));
        }
        if (coverage < MIN_VALIDATE_COVERAGE) {
            warnings.add(Map.of("code", "LOW_COVERAGE",
                "message", "整体覆盖率低于 60%: " + Math.round(coverage * 100) + "%"));
        }
        report.put("warnings", warnings);
        report.put("errors", List.of());
        // factor_validate 只读：不改变任何注册表状态（validated 由后续显式操作产生）。
        return report;
    }

    /** Forward-return RankIC, 5-bucket spread, top-bucket turnover and yearly IC stability. */
    private static Map<String, Object> researchEvidence(
            FactorDataProvider provider, Map<String, Map<String, Double>> values,
            List<String> dates, List<String> codes, LocalDate start, LocalDate end,
            List<Integer> horizons) {
        var out = new LinkedHashMap<String, Object>();
        out.put("level", "research");
        out.put("method", "forward_return_rank_ic_quantile_turnover");
        out.put("tests", horizons.size() * 7);
        out.put("caveats", List.of(
            "样本内研究证据，不构成样本外有效或可交易结论",
            "每个 horizon 同时看 RankIC、5 分层、换手与年度稳定，tests 为这些变体数；未做多重检验校正",
            "未计交易成本、涨跌停/停牌不可成交等约束"));
        int maxH = horizons.stream().mapToInt(Integer::intValue).max().orElse(1);
        LocalDate extendedEnd = end.plusDays((long) maxH * 3 + 20);
        var today = com.jujin.harness.market.TimeUtils.nowCn();
        if (extendedEnd.isAfter(today)) extendedEnd = today;
        provider.beginRange(start.toString(), extendedEnd.toString());
        provider.prefetch(codes);
        var allDates = new ArrayList<>(provider.tradingDates(start.toString(), extendedEnd.toString()));
        java.util.Collections.sort(allDates);
        var dateIndex = new HashMap<String, Integer>();
        for (int i = 0; i < allDates.size(); i++) dateIndex.put(allDates.get(i), i);
        var byHorizon = new LinkedHashMap<String, Object>();
        for (int h : horizons) {
            byHorizon.put(String.valueOf(h), researchHorizon(provider, values, dates,
                dateIndex, allDates, h));
        }
        out.put("byHorizon", byHorizon);
        return out;
    }

    private static Map<String, Object> researchHorizon(
            FactorDataProvider provider, Map<String, Map<String, Double>> values,
            List<String> dates, Map<String, Integer> dateIndex, List<String> allDates, int h) {
        var ics = new ArrayList<Double>();
        var years = new ArrayList<String>();
        var topSets = new ArrayList<java.util.Set<String>>();
        double[] bucketSum = new double[5];
        long[] bucketCount = new long[5];
        int skipped = 0;
        for (String date : dates) {
            var fv = values.get(date);
            Integer at = dateIndex.get(date);
            if (fv == null || fv.isEmpty() || at == null || at + h >= allDates.size()) {
                skipped++;
                continue;
            }
            String futureDate = allDates.get(at + h);
            var fwd = new LinkedHashMap<String, Double>();
            for (String code : fv.keySet()) {
                Double p0 = provider.value(code, date, "close");
                Double p1 = provider.value(code, futureDate, "close");
                if (p0 != null && p1 != null && Double.isFinite(p0) && Double.isFinite(p1)
                        && p0 > 0 && p1 > 0) {
                    fwd.put(code, p1 / p0 - 1.0);
                }
            }
            if (fwd.size() < 20) { skipped++; continue; }
            double ic = spearman(fv, fwd);
            if (!Double.isFinite(ic)) { skipped++; continue; }
            ics.add(ic);
            years.add(date.length() >= 4 ? date.substring(0, 4) : "unknown");
            if (ics.size() >= 1) topSets.add(new LinkedHashSet<>());
            var codesSorted = new ArrayList<>(fwd.keySet());
            codesSorted.sort(Comparator.comparingDouble((String c) -> fv.get(c))
                .thenComparing(c -> c));
            var top = topSets.get(topSets.size() - 1);
            for (int i = 0; i < codesSorted.size(); i++) {
                int bucket = Math.min(4, i * 5 / codesSorted.size());
                double y = fwd.get(codesSorted.get(i));
                bucketSum[bucket] += y;
                bucketCount[bucket]++;
                if (bucket == 4) top.add(codesSorted.get(i));
            }
        }
        double mean = ics.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double std = ics.size() < 2 ? 0 : Math.sqrt(ics.stream()
            .mapToDouble(v -> (v - mean) * (v - mean)).sum() / (ics.size() - 1));
        var bucketMeans = new ArrayList<Object>();
        for (int i = 0; i < 5; i++) bucketMeans.add(bucketCount[i] == 0 ? null
            : round(bucketSum[i] / bucketCount[i]));
        Double topMinusBottom = bucketCount[4] > 0 && bucketCount[0] > 0
            ? round(bucketSum[4] / bucketCount[4] - bucketSum[0] / bucketCount[0]) : null;
        boolean monotonic = bucketCount[4] > 0 && bucketCount[0] > 0;
        for (int i = 1; i < 5; i++) {
            if (bucketCount[i] == 0 || bucketCount[i - 1] == 0) { monotonic = false; break; }
            if (bucketSum[i] / bucketCount[i] < bucketSum[i - 1] / bucketCount[i - 1] - 1e-12) {
                monotonic = false; break;
            }
        }
        Double turnover = null;
        if (topSets.size() >= 2) {
            double sum = 0;
            for (int i = 1; i < topSets.size(); i++) {
                var prev = topSets.get(i - 1);
                var cur = topSets.get(i);
                int overlap = 0;
                for (String c : cur) if (prev.contains(c)) overlap++;
                sum += 1.0 - (double) overlap / Math.max(1, prev.size());
            }
            turnover = round(sum / (topSets.size() - 1));
        }
        var yearRows = new ArrayList<Map<String, Object>>();
        var grouped = new TreeMap<String, List<Double>>();
        for (int i = 0; i < ics.size(); i++) {
            grouped.computeIfAbsent(years.get(i), k -> new ArrayList<>()).add(ics.get(i));
        }
        for (var e : grouped.entrySet()) {
            var m = new LinkedHashMap<String, Object>();
            m.put("year", e.getKey());
            m.put("days", e.getValue().size());
            m.put("meanRankIc", round(e.getValue().stream().mapToDouble(Double::doubleValue)
                .average().orElse(0)));
            m.put("positiveRatio", round(e.getValue().stream().filter(v -> v > 0).count()
                * 1.0 / e.getValue().size()));
            yearRows.add(m);
        }
        var flags = new ArrayList<String>();
        if (ics.isEmpty()) flags.add("no-forward-data");
        if (ics.size() < 60) flags.add("small-sample");
        if (topSets.size() < 2) flags.add("no-turnover-sample");
        var out = new LinkedHashMap<String, Object>();
        out.put("horizonDays", h);
        out.put("icDays", ics.size());
        out.put("skippedDates", skipped);
        out.put("rankIcMean", ics.isEmpty() ? null : round(mean));
        out.put("rankIcStd", ics.size() < 2 ? null : round(std));
        out.put("icir", ics.size() >= 2 && std > 0 ? round(mean / std) : null);
        out.put("positiveIcRatio", ics.isEmpty() ? null
            : round(ics.stream().filter(v -> v > 0).count() * 1.0 / ics.size()));
        out.put("quantileMeanReturns", bucketMeans);
        out.put("topMinusBottom", topMinusBottom);
        out.put("monotonic", monotonic);
        out.put("turnoverTopQuantile", turnover);
        out.put("yearStability", yearRows);
        out.put("flags", flags);
        return out;
    }

    /** Descriptive evidence only: yearly stability, cross-sectional rank persistence, explicit caveats. */
    private static Map<String, Object> evidence(Map<String, Map<String, Double>> values,
                                                 List<String> dates, int codes, double coverage) {
        var out = new LinkedHashMap<String, Object>();
        out.put("level", "descriptive");
        boolean sufficient = coverage >= MIN_VALIDATE_COVERAGE && dates.size() >= 60 && codes >= 20;
        out.put("sufficientForResearch", sufficient);
        var years = new TreeMap<String, List<String>>();
        for (var d : dates) {
            String year = d != null && d.length() >= 4 ? d.substring(0, 4) : "unknown";
            years.computeIfAbsent(year, k -> new ArrayList<>()).add(d);
        }
        var yearRows = new ArrayList<Map<String, Object>>();
        for (var e : years.entrySet()) {
            var all = new ArrayList<Double>();
            int nonNull = 0;
            for (var d : e.getValue()) {
                var m = values.get(d);
                if (m == null) continue;
                nonNull += m.size();
                all.addAll(m.values());
            }
            int slots = e.getValue().size() * codes;
            var row = new LinkedHashMap<String, Object>();
            row.put("year", e.getKey());
            row.put("dates", e.getValue().size());
            row.put("codes", codes);
            row.put("rows", nonNull);
            row.put("coverage", Math.round((slots == 0 ? 0 : (double) nonNull / slots) * 10000) / 10000.0);
            if (!all.isEmpty()) {
                double mean = all.stream().mapToDouble(Double::doubleValue).average().orElse(0);
                double var = all.size() < 2 ? 0 : all.stream()
                    .mapToDouble(v -> (v - mean) * (v - mean)).sum() / (all.size() - 1);
                row.put("mean", round(mean));
                row.put("std", round(Math.sqrt(var)));
            }
            yearRows.add(row);
        }
        out.put("yearStability", yearRows);
        Double persistence = rankPersistence(values, dates);
        if (persistence != null) out.put("rankPersistence1d", persistence);
        var caveats = new ArrayList<String>();
        caveats.add("仅样本内描述统计：尚未计算远期收益 IC、分层收益、换手与样本外验证，不代表因子有效");
        if (!sufficient) caveats.add("样本量/覆盖率不足，结论不稳定");
        out.put("caveats", caveats);
        return out;
    }

    /** Mean lag-1 cross-sectional Spearman rank correlation of the factor with itself. */
    private static Double rankPersistence(Map<String, Map<String, Double>> values, List<String> dates) {
        var sortedDates = new ArrayList<>(dates);
        java.util.Collections.sort(sortedDates);
        double sum = 0;
        int n = 0;
        for (int i = 1; i < sortedDates.size(); i++) {
            var a = values.get(sortedDates.get(i - 1));
            var b = values.get(sortedDates.get(i));
            if (a == null || b == null) continue;
            double r = spearman(a, b);
            if (!Double.isNaN(r)) { sum += r; n++; }
        }
        return n == 0 ? null : round(sum / n);
    }

    private static double spearman(Map<String, Double> a, Map<String, Double> b) {
        var keys = new ArrayList<String>();
        for (var k : a.keySet()) if (b.containsKey(k) && a.get(k) != null && b.get(k) != null) keys.add(k);
        if (keys.size() < 20) return Double.NaN;
        var ra = ranks(a, keys);
        var rb = ranks(b, keys);
        double ma = 0, mb = 0;
        for (int i = 0; i < keys.size(); i++) { ma += ra[i]; mb += rb[i]; }
        ma /= keys.size(); mb /= keys.size();
        double num = 0, da = 0, db = 0;
        for (int i = 0; i < keys.size(); i++) {
            double x = ra[i] - ma, y = rb[i] - mb;
            num += x * y; da += x * x; db += y * y;
        }
        if (da == 0 || db == 0) return Double.NaN;
        return num / Math.sqrt(da * db);
    }

    private static double[] ranks(Map<String, Double> m, List<String> keys) {
        var order = new ArrayList<>(keys);
        order.sort(Comparator.comparingDouble((String k) -> m.get(k)));
        var out = new double[keys.size()];
        int i = 0;
        while (i < order.size()) {
            int j = i;
            while (j + 1 < order.size() && Double.compare(m.get(order.get(j + 1)),
                    m.get(order.get(i))) == 0) j++;
            double avg = (i + j) / 2.0 + 1;
            for (int k = i; k <= j; k++) out[keys.indexOf(order.get(k))] = avg;
            i = j + 1;
        }
        return out;
    }

    private Map<String, Double> resolveParams(FactorAst.ParsedFactor f,
                                              Map<String, ?> overrides) {
        var out = new LinkedHashMap<String, Double>();
        for (var p : f.params()) {
            Object raw = overrides != null && overrides.containsKey(p.name())
                ? overrides.get(p.name()) : p.defaultValue();
            Double v;
            if (p.type().equals("bool")) {
                if (raw instanceof Boolean b) v = b ? 1.0 : 0.0;
                else if (raw instanceof Number n) v = n.doubleValue() == 0 ? 0.0 : 1.0;
                else if (raw == null) v = 0.0;
                else return null;
            } else {
                if (raw instanceof Number n) v = n.doubleValue();
                else if (raw == null) return null;
                else return null;
            }
            out.put(p.name(), v);
        }
        if (overrides != null) {
            for (var k : overrides.keySet()) {
                if (!out.containsKey(k)) return null;
            }
        }
        return out;
    }

    private static Map<String, Object> noData(String sourceHash, String message) {
        var report = new LinkedHashMap<String, Object>();
        report.put("ok", true);
        report.put("valid", false);
        report.put("sourceHash", sourceHash);
        report.put("summary", Map.of("rows", 0, "coverage", 0.0, "nulls", 0));
        report.put("stats", null);
        report.put("preview", List.of());
        report.put("warnings", List.of());
        report.put("errors", List.of(Map.of("code", "NO_DATA", "message", message)));
        return report;
    }

    private static Map<String, Object> error(String code, String message) {
        var out = new LinkedHashMap<String, Object>();
        out.put("ok", false);
        out.put("error", Map.of("code", code, "message", message));
        return out;
    }

    private static Map<String, Object> stats(List<Double> values) {
        var sorted = new ArrayList<>(values);
        java.util.Collections.sort(sorted);
        double mean = values.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double variance = values.size() < 2 ? 0
            : values.stream().mapToDouble(v -> (v - mean) * (v - mean)).sum()
                / (values.size() - 1);
        var m = new LinkedHashMap<String, Object>();
        m.put("min", round(sorted.get(0)));
        m.put("p25", round(quantile(sorted, 0.25)));
        m.put("median", round(quantile(sorted, 0.5)));
        m.put("p75", round(quantile(sorted, 0.75)));
        m.put("max", round(sorted.get(sorted.size() - 1)));
        m.put("mean", round(mean));
        m.put("std", round(Math.sqrt(variance)));
        return m;
    }

    private static double quantile(List<Double> sorted, double q) {
        if (sorted.isEmpty()) return 0;
        double pos = q * (sorted.size() - 1);
        int lo = (int) Math.floor(pos);
        int hi = Math.min(sorted.size() - 1, lo + 1);
        double frac = pos - lo;
        return sorted.get(lo) * (1 - frac) + sorted.get(hi) * frac;
    }

    private static double round(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private static int countNodes(FactorAst.Expr e) {
        if (e instanceof FactorAst.Binary b) return 1 + countNodes(b.left()) + countNodes(b.right());
        if (e instanceof FactorAst.Unary u) return 1 + countNodes(u.operand());
        if (e instanceof FactorAst.Call c) {
            int n = 1;
            for (var a : c.args()) n += countNodes(a);
            return n;
        }
        return 1;
    }

    private static int depth(FactorAst.Expr e) {
        if (e instanceof FactorAst.Binary b) return 1 + Math.max(depth(b.left()), depth(b.right()));
        if (e instanceof FactorAst.Unary u) return 1 + depth(u.operand());
        if (e instanceof FactorAst.Call c) {
            int d = 0;
            for (var a : c.args()) d = Math.max(d, depth(a));
            return 1 + d;
        }
        return 1;
    }
}
