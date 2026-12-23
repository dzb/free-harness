package com.jujin.harness.app.diagnosis;

import com.jujin.harness.diagnosis.DiagnosisFingerprint;
import com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.store.KLineStore;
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

    private final BatchScoreEngine scoreEngine;

    @Inject
    public AnalysisEvidenceService(BatchScoreEngine scoreEngine) {
        this.scoreEngine = scoreEngine;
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

        var crossSection = buildCrossSection(code, market, asOf);
        return fromScore(code, asOf, styleId, normalizedStyle, score, generatedAt, flags, crossSection);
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

        String seed = code + "|" + asOf + "|" + styleId + "|" + normalizedStyle + "|"
            + composite + "|" + coverage + "|" + generatedAt + "|" + sorted(contributions)
            + "|" + sorted(dims) + "|" + missing + "|"
            + (crossSection == null ? "" : crossSection.snapshotSeed());
        String snapshot = DiagnosisFingerprint.sha256(seed);
        return new AnalysisEvidencePack(AnalysisEvidencePack.SCHEMA_VERSION, code, asOf.toString(),
            styleId, snapshot, composite, coverage, dims, contributions, missing, generatedAt,
            List.copyOf(flags), crossSection);
    }

    /** Load 30 latest A-share closes and industry snapshot through DuckDB, then compute context.
     * Any unavailable data yields a flagged, partially-empty context (never an exception). */
    private static AnalysisEvidencePack.CrossSectionContext buildCrossSection(
            String code, Market market, LocalDate asOf) {
        if (market != Market.CN) return null;
        try {
            var reader = DuckDbAnalyticsReader.fromEnvironment();
            if (reader == null) return crossSectionUnavailable(asOf, "cross-section-engine-unavailable");
            var rows = reader.recentDailyCloses(Market.CN, KLineStore.Period.DAILY, 30);
            if (rows == null || rows.isEmpty()) return crossSectionUnavailable(asOf, "cross-section-unavailable");
            Map<String, String> industries = null;
            try {
                industries = reader.industrySnapshotAt(asOf);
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
        for (var e : byCode.entrySet()) {
            var list = e.getValue();
            list.sort(java.util.Comparator.comparing(KLineStore.CodeClose::date));
            int n = list.size();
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
            + "|" + generatedAt + "|unavailable");
        return new AnalysisEvidencePack(AnalysisEvidencePack.SCHEMA_VERSION, code,
            asOf.toString(), styleId, snapshot, null, null, Map.of(), Map.of(), List.of(),
            generatedAt, List.copyOf(flags));
    }

    /** Diagnosis style -> scoring profile id (quant uses the AIGU quantitative profile). */
    static String normalizeStyle(String styleId) {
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
