package com.jujin.harness.app.diagnosis;

import com.jujin.harness.diagnosis.DiagnosisFingerprint;
import com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.harness.strategy.BatchScoreEngine;
import com.jujin.harness.strategy.StockScore;
import com.jujin.freeway.ioc.annotation.Inject;
import java.time.LocalDate;
import java.util.ArrayList;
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

        return fromScore(code, asOf, styleId, normalizedStyle, score, generatedAt, flags);
    }

    /** Pure mapping from an already-computed score (also used by tests). */
    static AnalysisEvidencePack fromScore(String code, LocalDate asOf, String styleId,
                                          String normalizedStyle, StockScore score,
                                          String generatedAt, List<String> initialFlags) {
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
            + "|" + sorted(dims) + "|" + missing;
        String snapshot = DiagnosisFingerprint.sha256(seed);
        return new AnalysisEvidencePack(AnalysisEvidencePack.SCHEMA_VERSION, code, asOf.toString(),
            styleId, snapshot, composite, coverage, dims, contributions, missing, generatedAt,
            List.copyOf(flags));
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
