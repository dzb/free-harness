package com.jujin.harness.app.diagnosis;

import com.jujin.freeway.db.Database;
import com.jujin.harness.diagnosis.DiagnosisFingerprint;
import com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.factor.dsl.DslArtifact;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.factor.panel.CustomFactorPanelStore;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.harness.strategy.BatchScoreEngine;
import com.jujin.harness.strategy.StockScore;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deterministic evidence-pack builder for a diagnosis run.
 *
 * <p>Uses the same scoring engine / PIT stores as screening and backtesting.  This
 * deliberately runs before the LLM graph so the model receives an anchored set of
 * numbers (scores, factor contributions, coverage, data freshness) and never has
 * to recompute them in prose.  Failures degrade to a flagged empty pack: they
 * must not abort a diagnosis (SQLite fallback is always a valid state).
 */
public final class AnalysisEvidenceService {

    private static final Logger LOG = LoggerFactory.getLogger(AnalysisEvidenceService.class);

    static final int MAX_CUSTOM_FACTOR_EVIDENCE = 30;

    private final BatchScoreEngine scoreEngine;
    private final Database db;

    @Inject
    public AnalysisEvidenceService(BatchScoreEngine scoreEngine) {
        this(scoreEngine, null);
    }

    /** Database lets DuckDB reads participate in source-fingerprint freshness checks. */
    public AnalysisEvidenceService(BatchScoreEngine scoreEngine, Database db) {
        this.scoreEngine = scoreEngine;
        this.db = db;
    }

    private static DuckDbAnalyticsReader analytics(Database db) {
        return db == null ? DuckDbAnalyticsReader.fromEnvironment()
            : DuckDbAnalyticsReader.fromEnvironment(db);
    }

    /** Best-effort wrapper for direct graph entry points: never throws, null means no pack. */
    public AnalysisEvidencePack buildSafe(String code, Market market, String styleId) {
        try { return build(code, market, styleId); }
        catch (Exception e) {
            LOG.warn("diagnosis evidence build failed for {}: {}", code, e.getMessage());
            return null;
        }
    }

    /** Build the pack for a diagnosis.  Never throws for scoring/data failures. */
    public AnalysisEvidencePack build(String code, Market market, String styleId) {
        LocalDate asOf = TimeUtils.nowCn();
        String normalizedStyle = normalizeStyle(styleId);
        var flags = new ArrayList<String>();
        String generatedAt = "";
        try {
            var manifest = DuckDbAnalyticsReader.manifestSummary();
            Object exists = manifest.get("exists");
            Object valid = manifest.get("valid");
            if (Boolean.TRUE.equals(exists) && Boolean.TRUE.equals(valid)) {
                Object ga = manifest.get("generatedAt");
                if (ga != null) generatedAt = String.valueOf(ga);
            } else if (!Boolean.TRUE.equals(exists)) {
                flags.add("analytics-manifest-missing");
            } else {
                flags.add("analytics-manifest-invalid");
            }
        } catch (Exception e) {
            LOG.debug("analytics manifest summary unavailable: {}", e.getMessage());
            flags.add("analytics-manifest-unavailable");
        }

        if (scoreEngine == null) {
            flags.add("score-engine-unavailable");
            return unavailable(code, asOf, styleId, generatedAt, flags);
        }
        StockScore score = null;
        try {
            score = scoreEngine.scoreStock(StockIdentity.of(code, market));
        } catch (Exception e) {
            LOG.warn("diagnosis evidence score failed for {}: {}", code, e.getMessage());
            flags.add("score-error");
        }
        if (score == null) {
            if (!flags.contains("score-error")) flags.add("score-unavailable");
            return unavailable(code, asOf, styleId, generatedAt, flags);
        }

        var crossSection = buildCrossSection(code, market, asOf, db);
        String panelDate = crossSection != null && crossSection.asOf() != null && !crossSection.asOf().isBlank()
            ? crossSection.asOf() : asOf.toString();
        var customFactors = buildCustomFactors(code, panelDate, flags);
        var baseline = buildConditionalBaseline(panelDate, db);
        if (baseline == null) flags.add("conditional-baseline-unavailable");
        return fromScore(code, asOf, styleId, normalizedStyle, score, generatedAt, flags, crossSection,
            customFactors, baseline);
    }

    /** Pure mapping from an already-computed score (also used by tests). */
    static AnalysisEvidencePack fromScore(String code, LocalDate asOf, String styleId,
                                          String normalizedStyle, StockScore score,
                                          String generatedAt, List<String> initialFlags) {
        return fromScore(code, asOf, styleId, normalizedStyle, score, generatedAt, initialFlags, null);
    }

    static AnalysisEvidencePack fromScore(String code, LocalDate asOf, String styleId,
                                          String normalizedStyle, StockScore score,
                                          String generatedAt, List<String> initialFlags,
                                          AnalysisEvidencePack.CrossSectionContext crossSection) {
        return fromScore(code, asOf, styleId, normalizedStyle, score, generatedAt, initialFlags,
            crossSection, List.of());
    }

    static AnalysisEvidencePack fromScore(String code, LocalDate asOf, String styleId,
                                          String normalizedStyle, StockScore score,
                                          String generatedAt, List<String> initialFlags,
                                          AnalysisEvidencePack.CrossSectionContext crossSection,
                                          List<AnalysisEvidencePack.CustomFactorEvidence> customFactors) {
        return fromScore(code, asOf, styleId, normalizedStyle, score, generatedAt, initialFlags,
            crossSection, customFactors, null);
    }

    static AnalysisEvidencePack fromScore(String code, LocalDate asOf, String styleId,
                                          String normalizedStyle, StockScore score,
                                          String generatedAt, List<String> initialFlags,
                                          AnalysisEvidencePack.CrossSectionContext crossSection,
                                          List<AnalysisEvidencePack.CustomFactorEvidence> customFactors,
                                          AnalysisEvidencePack.ConditionalBaseline conditionalBaseline) {
        var flags = new ArrayList<String>(initialFlags == null ? List.of() : initialFlags);
        var dims = new LinkedHashMap<String, Double>();
        dims.put("technical", score.techScore());
        dims.put("fundamental", score.fundamentalScore());
        dims.put("sentiment", score.sentimentScore());
        dims.put("flow", score.flowScore());
        dims.put("valuation", score.valuationScore());
        dims.put("value", score.valueScore());
        dims.put("momentum", score.momentumScore());
        dims.put("garp", score.garpScore());
        dims.put("aigu", score.aiguScore());
        dims.put("entryTiming", score.entryTimingScore());

        var profile = normalizedStyle; // value / momentum / garp / aigu
        Map<String, Double> contributions = score.factorContributions().getOrDefault(profile, Map.of());
        List<String> missing = score.missingFactors().getOrDefault(profile, List.of());
        Double coverage = score.scoreCoverage().get(profile);
        if (coverage == null) coverage = 1.0;
        if (coverage < 0.8) flags.add("low-coverage");
        if (!missing.isEmpty()) flags.add("missing-factors");
        double composite = score.compositeFor(profile);
        if (!Double.isFinite(composite)) flags.add("score-non-finite");
        if (missing.isEmpty() && contributions.isEmpty()) flags.add("no-factor-contributions");

        // analyticsGeneratedAt is an export timestamp, not data identity: keep it as
        // display metadata, not in the deterministic snapshot id. Flags ARE identity.
        String seed = code + "|" + asOf + "|" + styleId + "|" + normalizedStyle + "|"
            + composite + "|" + coverage + "|" + sorted(contributions)
            + "|" + sorted(dims) + "|" + missing + "|flags=" + flagKey(flags) + "|"
            + (crossSection == null ? "" : crossSection.snapshotSeed()) + "|"
            + (customFactors == null ? "" : customFactors.stream()
                .map(AnalysisEvidencePack.CustomFactorEvidence::snapshotSeed)
                .collect(java.util.stream.Collectors.joining("||"))) + "|"
            + (conditionalBaseline == null ? "" : conditionalBaseline.snapshotSeed());
        String snapshot = DiagnosisFingerprint.sha256(seed);
        return new AnalysisEvidencePack(AnalysisEvidencePack.SCHEMA_VERSION, code, asOf.toString(),
            styleId, snapshot, composite, coverage, dims, contributions, missing, generatedAt,
            List.copyOf(flags), crossSection, customFactors, conditionalBaseline);
    }

    /** HS300 5-year daily bars → current 20d return quintile's historical 20d forward-return base rate. */
    static AnalysisEvidencePack.ConditionalBaseline buildConditionalBaseline(String asOfDate, Database db) {
        try {
            LocalDate date;
            try { date = LocalDate.parse(asOfDate); } catch (Exception e) { return null; }
            var reader = analytics(db);
            if (reader == null) return null;
            List<KLineBar> bars = null;
            for (String code : List.of("000300", "SH000300", "sh000300")) {
                bars = reader.queryIndex(code, date.minusYears(5), date);
                if (bars != null && !bars.isEmpty()) break;
            }
            if (bars == null || bars.isEmpty()) return null;
            return computeConditionalBaseline(bars, 20);
        } catch (Exception e) {
            LOG.warn("conditional base-rate evidence unavailable: {}", e.getMessage());
            return null;
        }
    }

    /** Pure conditional base-rate computation (used by tests). */
    static AnalysisEvidencePack.ConditionalBaseline computeConditionalBaseline(
            List<? extends KLineBar> bars, int horizonDays) {
        if (bars == null || bars.size() < 45) return null;
        var clean = new ArrayList<KLineBar>();
        for (var b : bars) {
            if (b != null && b.date() != null && b.close() != null && b.close().signum() > 0) clean.add(b);
        }
        clean.sort(java.util.Comparator.comparing(KLineBar::date));
        int n = clean.size();
        int lb = 20;
        if (n < lb + horizonDays + 5) return null;
        double[] past = new double[n];
        java.util.Arrays.fill(past, Double.NaN);
        for (int i = lb; i < n; i++) {
            double base = clean.get(i - lb).close().doubleValue();
            if (base > 0) past[i] = clean.get(i).close().doubleValue() / base - 1.0;
        }
        int validPast = 0;
        for (int i = lb; i < n; i++) if (!Double.isNaN(past[i])) validPast++;
        if (validPast < 20 || Double.isNaN(past[n - 1])) return null;
        // Each historical day is bucketed only from its own expanding history.
        // Using the whole sample here would leak later returns into earlier labels.
        int[] bucketAt = expandingQuintiles(past, lb);
        int currentBucket = bucketAt[n - 1];
        if (currentBucket <= 0) return null;
        var conditional = new ArrayList<Double>();
        var all = new ArrayList<Double>();
        for (int i = lb; i < n - horizonDays; i++) {
            if (Double.isNaN(past[i])) continue;
            double base = clean.get(i).close().doubleValue();
            if (base <= 0) continue;
            double fwd = clean.get(i + horizonDays).close().doubleValue() / base - 1.0;
            all.add(fwd);
            if (bucketAt[i] == currentBucket) conditional.add(fwd);
        }
        if (all.isEmpty() || conditional.isEmpty()) return null;
        var condSorted = new ArrayList<>(conditional);
        var allSorted = new ArrayList<>(all);
        java.util.Collections.sort(condSorted);
        java.util.Collections.sort(allSorted);
        var flags = new ArrayList<String>();
        if (conditional.size() < 30) flags.add("small-sample");
        flags.add("overlapping-windows");
        flags.add("multiple-conditions-tested");
        return new AnalysisEvidencePack.ConditionalBaseline(clean.get(n - 1).date().toString(),
            "HS300", "trailing_20d_return_quintile=" + currentBucket, horizonDays, n,
            conditional.size(), 5, round4(past[n - 1]), round4(breadth(condSorted)),
            round4(median(condSorted)), round4(quantile(condSorted, 0.25)),
            round4(quantile(condSorted, 0.75)), round4(breadth(allSorted)),
            round4(median(allSorted)), List.copyOf(flags));
    }

    private static int quintile(double percentileRank) {
        return Math.min(5, Math.max(1, (int) (percentileRank / 20.0) + 1));
    }
    /** Expanding-window quintile labels; a later bar can never change an earlier label. */
    static int[] expandingQuintiles(double[] past, int lookback) {
        int[] out = new int[past.length];
        java.util.Arrays.fill(out, -1);
        var sorted = new ArrayList<Double>();
        for (int i = lookback; i < past.length; i++) {
            if (Double.isNaN(past[i])) continue;
            int pos = java.util.Collections.binarySearch(sorted, past[i]);
            if (pos < 0) pos = -pos - 1;
            sorted.add(pos, past[i]);
            out[i] = quintile(percentileRank(sorted, past[i]));
        }
        return out;
    }


    private static double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }

    /**
     * 已发布/已校验 Factor DSL 因子在 {@code panelDate}、默认参数（空 params）面板里的值。
     * 只读 custom_factor_panel（DuckDB Parquet，失败回退原 JSON 文件）；没有面板的因子不展示。
     */
    static List<AnalysisEvidencePack.CustomFactorEvidence> buildCustomFactors(
            String code, String panelDate, List<String> flags) {
        try {
            return buildCustomFactors(code, panelDate, flags,
                new FactorDslRegistry(), new CustomFactorPanelStore());
        } catch (Exception e) {
            LOG.warn("custom factor evidence unavailable: {}", e.getMessage());
            if (flags != null) flags.add("custom-factor-unavailable");
            return List.of();
        }
    }

    static List<AnalysisEvidencePack.CustomFactorEvidence> buildCustomFactors(
            String code, String panelDate, List<String> flags,
            FactorDslRegistry registry, CustomFactorPanelStore panels) {
        var arts = new ArrayList<DslArtifact>();
            arts.addAll(registry.list("published", null, FactorDslRegistry.MAX_LIST));
            arts.addAll(registry.list("validated", null, FactorDslRegistry.MAX_LIST));
            var out = new ArrayList<AnalysisEvidencePack.CustomFactorEvidence>();
            for (var art : arts) {
                String ref = "custom:" + art.id() + "@" + art.version();
                try {
                    var key = panels.key(ref, Map.of(), "CN");
                    var values = panels.read(key, panelDate);
                    if (values == null || values.isEmpty()) continue;
                    Double v = values.get(code);
                    if (v == null) continue;
                    out.add(new AnalysisEvidencePack.CustomFactorEvidence(ref, art.name(),
                        art.status().wire(), art.sourceHash(), v, percentileIn(values, v), panelDate));
                } catch (Exception e) {
                    LOG.debug("custom factor evidence skipped {}: {}", ref, e.getMessage());
                    if (flags != null) flags.add("custom-factor-error:" + ref);
                }
            }
            out.sort(java.util.Comparator
                .comparing((AnalysisEvidencePack.CustomFactorEvidence c) ->
                    "published".equals(c.status()) ? 0 : 1)
                .thenComparing(AnalysisEvidencePack.CustomFactorEvidence::ref));
            if (out.size() > MAX_CUSTOM_FACTOR_EVIDENCE) {
                if (flags != null) flags.add("custom-factors-truncated:" + out.size());
                out = new ArrayList<>(out.subList(0, MAX_CUSTOM_FACTOR_EVIDENCE));
            }
            return out;
    }

    private static double percentileIn(Map<String, Double> values, double v) {
        int less = 0, equal = 0;
        for (double x : values.values()) {
            if (x < v) less++;
            else if (x == v) equal++;
        }
        return values.isEmpty() ? 0 : (less + 0.5 * equal) * 100.0 / values.size();
    }

    /** Load 30 latest A-share closes and industry snapshot through DuckDB, then compute context.
     * Any unavailable data yields a flagged, partially-empty context (never an exception). */
    private static AnalysisEvidencePack.CrossSectionContext buildCrossSection(
            String code, Market market, LocalDate asOf, Database db) {
        if (market != Market.CN) return null;
        try {
            var reader = analytics(db);
            if (reader == null) return crossSectionUnavailable(asOf, "cross-section-engine-unavailable");
            var rows = reader.recentDailyCloses(Market.CN, KLineStore.Period.DAILY, 30);
            if (rows == null || rows.isEmpty()) return crossSectionUnavailable(asOf, "cross-section-unavailable");
            LocalDate latest = null;
            for (var r : rows) {
                if (r.date() != null && (latest == null || r.date().isAfter(latest))) latest = r.date();
            }
            Map<String, String> industries = null;
            try {
                // PIT: use the industry state known on the cross-section's data date,
                // not "today" (which may be a weekend/holiday later than the prices).
                industries = reader.industrySnapshotAt(latest == null ? asOf : latest);
            } catch (Exception e) {
                LOG.debug("cross-section industry snapshot failed: {}", e.getMessage());
            }
            return computeCrossSection(code, asOf, rows, industries);
        } catch (Exception e) {
            LOG.warn("cross-section evidence failed for {}: {}", code, e.getMessage());
            return crossSectionUnavailable(asOf, "cross-section-error");
        }
    }

    static AnalysisEvidencePack.CrossSectionContext crossSectionUnavailable(
            LocalDate asOf, String flag) {
        return new AnalysisEvidencePack.CrossSectionContext(asOf.toString(), "", null, null,
            null, null, null, null, null, null, null, null, null, List.of(flag));
    }

    /** Pure computation used by tests and production once the bulk rows are loaded. */
    static AnalysisEvidencePack.CrossSectionContext computeCrossSection(
            String code, LocalDate asOf, List<KLineStore.CodeClose> rows,
            Map<String, String> industries) {
        var byCode = new HashMap<String, List<KLineStore.CodeClose>>();
        LocalDate latest = null;
        for (var r : rows) {
            if (r.code() == null || r.date() == null || r.close() == null) continue;
            byCode.computeIfAbsent(r.code(), k -> new ArrayList<>()).add(r);
            if (latest == null || r.date().isAfter(latest)) latest = r.date();
        }
        var ret5 = new HashMap<String, Double>();
        var ret20 = new HashMap<String, Double>();
        int staleCodes = 0;
        for (var e : byCode.entrySet()) {
            var list = e.getValue();
            list.sort(java.util.Comparator.comparing(KLineStore.CodeClose::date));
            int n = list.size();
            // A suspended / missing-latest-bar stock has a stale last close. Do not
            // compare that old close as if it were today's 5/20-day return.
            if (latest != null && !latest.equals(list.get(n - 1).date())) {
                staleCodes++;
                continue;
            }
            if (n >= 6 && list.get(n - 6).close().signum() > 0) {
                ret5.put(e.getKey(), list.get(n - 1).close().doubleValue()
                    / list.get(n - 6).close().doubleValue() - 1.0);
            }
            if (n >= 21 && list.get(n - 21).close().signum() > 0) {
                ret20.put(e.getKey(), list.get(n - 1).close().doubleValue()
                    / list.get(n - 21).close().doubleValue() - 1.0);
            }
        }
        var vals = new ArrayList<Double>(ret20.values());
        java.util.Collections.sort(vals);
        var flags = new ArrayList<String>();
        if (staleCodes > 0) flags.add("cross-section-stale-bars-excluded");
        boolean industryMapMissing = industries == null || industries.isEmpty();
        if (industryMapMissing) flags.add("industry-unavailable");
        if (vals.size() < 20) flags.add("cross-section-sample-small");
        String industry = industries == null ? null : industries.get(code);
        if (industry == null || industry.isBlank()) flags.add("industry-missing");

        var industryVals = new ArrayList<Double>();
        if (industry != null && !industry.isBlank()) {
            for (var e : ret20.entrySet()) {
                if (industry.equals(industries == null ? null : industries.get(e.getKey()))) {
                    industryVals.add(e.getValue());
                }
            }
            java.util.Collections.sort(industryVals);
            if (industryVals.size() < 5) flags.add("industry-sample-small");
        }
        Double r5 = ret5.get(code), r20 = ret20.get(code);
        if (r20 == null) flags.add("cross-section-stock-missing");
        Double mp = vals.size() >= 20 && r20 != null ? percentileRank(vals, r20) : null;
        Double ip = industryVals.size() >= 5 && r20 != null ? percentileRank(industryVals, r20) : null;
        return new AnalysisEvidencePack.CrossSectionContext(
            (latest == null ? asOf : latest).toString(), industry == null ? "" : industry,
            vals.size(), industryVals.isEmpty() ? null : industryVals.size(), r5, r20,
            mp, ip,
            vals.size() >= 20 ? median(vals) : null,
            vals.size() >= 20 ? breadth(vals) : null,
            vals.size() >= 20 ? quantile(vals, 0.9) - quantile(vals, 0.1) : null,
            industryVals.size() >= 5 ? median(industryVals) : null,
            industryVals.size() >= 5 ? breadth(industryVals) : null,
            List.copyOf(flags));
    }

    private static double percentileRank(List<Double> sorted, double x) {
        int less = 0, equal = 0;
        for (double v : sorted) {
            if (v < x) less++;
            else if (v == x) equal++;
        }
        return (less + 0.5 * equal) * 100.0 / sorted.size();
    }

    private static double median(List<Double> sorted) { return quantile(sorted, 0.5); }

    private static double breadth(List<Double> sorted) {
        int up = 0;
        for (double v : sorted) if (v > 0) up++;
        return up * 1.0 / sorted.size();
    }

    private static double quantile(List<Double> sorted, double q) {
        if (sorted.isEmpty()) return 0;
        double p = Math.max(0, Math.min(1, q)) * (sorted.size() - 1);
        int lo = (int) Math.floor(p), hi = (int) Math.ceil(p);
        return sorted.get(lo) + (sorted.get(hi) - sorted.get(lo)) * (p - lo);
    }

    private static AnalysisEvidencePack unavailable(String code, LocalDate asOf, String styleId,
                                                     String generatedAt, List<String> flags) {
        String snapshot = DiagnosisFingerprint.sha256(code + "|" + asOf + "|" + styleId
            + "|unavailable|flags=" + flagKey(flags));
        return new AnalysisEvidencePack(AnalysisEvidencePack.SCHEMA_VERSION, code,
            asOf.toString(), styleId, snapshot, null, null, Map.of(), Map.of(), List.of(),
            generatedAt, List.copyOf(flags));
    }

    private static String flagKey(List<String> flags) {
        return flags == null ? "" : String.join(",", new java.util.TreeSet<>(flags));
    }

    /** Diagnosis style -> scoring profile id (quant uses the AIGU quantitative profile). */
    public static String normalizeStyle(String styleId) {
        String s = styleId == null ? "" : styleId.strip().toLowerCase(java.util.Locale.ROOT);
        return switch (s) {
            case "momentum", "trend" -> "momentum";
            case "garp", "growth" -> "garp";
            case "quant", "aigu", "aigu2" -> "aigu";
            default -> "value";
        };
    }

    private static String sorted(Map<String, Double> m) {
        var t = new TreeMap<String, Double>(m);
        var sb = new StringBuilder();
        for (var e : t.entrySet()) sb.append(e.getKey()).append('=').append(e.getValue()).append(';');
        return sb.toString();
    }
}
