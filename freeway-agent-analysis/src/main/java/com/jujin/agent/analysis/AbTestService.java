package com.jujin.agent.analysis;

import com.jujin.agent.data.Market;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Runs two diagnosis modes against the same stock and compares outputs.
 * Used for evaluating prompt/model changes without running full backtests.
 */
public final class AbTestService {

    private final AnalyseGraph graph;

    public AbTestService(AnalyseGraph graph) {
        this.graph = graph;
    }

    public Map<String, Object> run(String code, Market market,
                                    String modeA, String modeB) {
        var result = new LinkedHashMap<String, Object>();
        long t0, t1;

        // Variant A
        t0 = System.currentTimeMillis();
        var rA = runVariant(code, market, modeA);
        t1 = System.currentTimeMillis();
        result.put("variant_a", toMap(rA, t1 - t0));

        // Variant B
        t0 = System.currentTimeMillis();
        var rB = runVariant(code, market, modeB);
        t1 = System.currentTimeMillis();
        result.put("variant_b", toMap(rB, t1 - t0));

        // Comparison
        boolean sameDec = rA.decision() == rB.decision();
        int confDiff = Math.abs(rA.confidence().intValue() - rB.confidence().intValue());
        result.put("comparison", Map.of(
            "same_decision", sameDec,
            "confidence_diff", confDiff,
            "decision_a", rA.decision().name(),
            "decision_b", rB.decision().name()));
        return result;
    }

    private DiagnosisResult runVariant(String code, Market market, String mode) {
        return "light".equals(mode) ? graph.diagnoseLight(code, market)
            : "medium".equals(mode) ? graph.diagnoseMedium(code, market)
            : graph.diagnose(code, market);
    }

    private static Map<String, Object> toMap(DiagnosisResult r, long elapsed) {
        return Map.of("decision", r.decision().name(), "confidence", r.confidence(),
            "position", r.position(), "elapsed_ms", elapsed);
    }
}
