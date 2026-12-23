package com.jujin.harness.diagnosis.report;

import com.jujin.harness.diagnosis.DiagnosisResult;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Structured decision dossier (ReportV2).
 *
 * <p>It is a lossless view over an existing {@link DiagnosisResult}: the
 * narrative stays intact, but the auditable claims are isolated and each one
 * references the deterministic evidence snapshot. It never generates new facts.
 */
public record DiagnosisReportV2(
    String schemaVersion,
    String ticker,
    String tickerName,
    String date,
    String decision,
    Double confidence,
    Double position,
    String keyFactor,
    String reasoning,
    String invalidation,
    String confidenceBasis,
    List<String> assumptions,
    List<ClaimEvidence> claims,
    String evidenceSnapshotId,
    DataQuality dataQuality,
    String investmentPlan,
    String tradingPlan
) {
    public static final String SCHEMA_VERSION = "diagnosis-report-v2";

    public DiagnosisReportV2 {
        assumptions = assumptions == null ? List.of() : List.copyOf(assumptions);
        claims = claims == null ? List.of() : List.copyOf(claims);
        keyFactor = keyFactor == null ? "" : keyFactor;
        reasoning = reasoning == null ? "" : reasoning;
        invalidation = invalidation == null ? "" : invalidation;
        confidenceBasis = confidenceBasis == null ? "" : confidenceBasis;
        evidenceSnapshotId = evidenceSnapshotId == null ? "" : evidenceSnapshotId;
        investmentPlan = investmentPlan == null ? "" : investmentPlan;
        tradingPlan = tradingPlan == null ? "" : tradingPlan;
    }

    public record ClaimEvidence(String kind, String text, List<String> evidenceRefs) {
        public ClaimEvidence {
            text = text == null ? "" : text;
            evidenceRefs = evidenceRefs == null ? List.of() : List.copyOf(evidenceRefs);
        }
    }

    public record DataQuality(Double coverage, List<String> missingFactors,
                              List<String> flags, String analyticsGeneratedAt,
                              int claims, int claimsWithEvidence) {
        public DataQuality {
            missingFactors = missingFactors == null ? List.of() : List.copyOf(missingFactors);
            flags = flags == null ? List.of() : List.copyOf(flags);
            analyticsGeneratedAt = analyticsGeneratedAt == null ? "" : analyticsGeneratedAt;
        }
    }

    /** Build a structured view from an existing result. No facts are invented. */
    public static DiagnosisReportV2 of(DiagnosisResult r) {
        var pack = r.evidencePack();
        boolean usable = pack != null && pack.hasUsableEvidence();
        List<String> refs = !usable || pack.snapshotId().isBlank()
            ? List.of() : List.of("evidence:" + pack.snapshotId());
        var claims = new ArrayList<ClaimEvidence>();
        if (!blank(r.keyFactor())) claims.add(new ClaimEvidence("key_factor", r.keyFactor(), refs));
        if (!blank(r.invalidation())) claims.add(new ClaimEvidence("invalidation", r.invalidation(), refs));
        if (!blank(r.confidenceBasis())) claims.add(new ClaimEvidence("confidence_basis", r.confidenceBasis(), refs));
        var assumptions = new ArrayList<String>();
        String rawAssumptions = r.assumptions() == null ? "" : r.assumptions();
        for (String line : rawAssumptions.split("\\n")) {
            String s = line.strip();
            if (s.startsWith("- ")) s = s.substring(2).strip();
            if (!s.isBlank()) {
                assumptions.add(s);
                claims.add(new ClaimEvidence("assumption", s, refs));
            }
        }
        int withEvidence = (int) claims.stream().filter(c -> !c.evidenceRefs().isEmpty()).count();
        var flags = new ArrayList<String>(pack == null ? List.of("no-evidence-pack") : pack.flags());
        if (pack != null && !usable) flags.add("evidence-unavailable");
        if (usable && withEvidence == 0 && !claims.isEmpty()) flags.add("claims-without-evidence");
        var dq = new DataQuality(pack == null ? null : pack.coverage(),
            pack == null ? List.of() : pack.missingFactors(), flags,
            pack == null ? "" : pack.analyticsGeneratedAt(), claims.size(), withEvidence);
        return new DiagnosisReportV2(SCHEMA_VERSION, r.ticker(), r.tickerName(), r.date(),
            r.decision() == null ? "" : r.decision().name(),
            r.confidence() == null ? null : r.confidence().doubleValue(),
            r.position() == null ? null : r.position().doubleValue(),
            r.keyFactor(), r.reasoning(), r.invalidation(), r.confidenceBasis(), assumptions,
            claims, usable ? pack.snapshotId() : "", dq,
            r.investmentPlan(), r.tradingPlan());
    }

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("schemaVersion", schemaVersion);
        m.put("ticker", ticker);
        m.put("tickerName", tickerName == null ? "" : tickerName);
        m.put("date", date == null ? "" : date);
        m.put("decision", decision);
        m.put("confidence", confidence == null ? 0.0 : confidence);
        m.put("position", position == null ? 0.0 : position);
        m.put("keyFactor", keyFactor);
        m.put("reasoning", reasoning);
        m.put("invalidation", invalidation);
        m.put("confidenceBasis", confidenceBasis);
        m.put("assumptions", assumptions);
        var list = new ArrayList<Map<String, Object>>();
        for (var c : claims) {
            var cm = new LinkedHashMap<String, Object>();
            cm.put("kind", c.kind());
            cm.put("text", c.text());
            cm.put("evidenceRefs", c.evidenceRefs());
            list.add(cm);
        }
        m.put("claims", list);
        m.put("evidenceSnapshotId", evidenceSnapshotId);
        var dq = new LinkedHashMap<String, Object>();
        if (dataQuality.coverage() != null) dq.put("coverage", dataQuality.coverage());
        dq.put("missingFactors", dataQuality.missingFactors());
        dq.put("flags", dataQuality.flags());
        dq.put("analyticsGeneratedAt", dataQuality.analyticsGeneratedAt());
        dq.put("claims", dataQuality.claims());
        dq.put("claimsWithEvidence", dataQuality.claimsWithEvidence());
        m.put("dataQuality", dq);
        m.put("investmentPlan", investmentPlan);
        m.put("tradingPlan", tradingPlan);
        return m;
    }

    private static boolean blank(String s) { return s == null || s.isBlank(); }
}
