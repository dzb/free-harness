package com.jujin.harness.diagnosis;

import com.jujin.harness.market.StockInfo;
import com.jujin.freeway.commons.json.JsonUtils;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Progress event emitted during the diagnosis DAG execution. */
public record DiagnosisEvent(
    String node,          // node name: "collect", "market", "sentiment", ...
    String status,        // "start", "done", "error", "result"
    String label,         // human-readable label in Chinese: "技术分析", "基本面", ...
    String message,       // brief status message or error text
    int progress,         // 0-100 estimated progress
    Map<String, String> extra  // optional extra fields (sentiment, summary preview, etc.)
) {
    public static DiagnosisEvent start(String node, String label, int progress) {
        return new DiagnosisEvent(node, "start", label, "", progress, Map.of());
    }

    public static DiagnosisEvent done(String node, String label, int progress,
                                       String sentiment, String summary) {
        var extra = new LinkedHashMap<String, String>();
        extra.put("sentiment", sentiment != null ? sentiment : "");
        extra.put("summary", summary != null ? summary : "");
        return new DiagnosisEvent(node, "done", label, "", progress, extra);
    }

    public static DiagnosisEvent error(String node, String label, int progress, String err) {
        return new DiagnosisEvent(node, "error", label, err, progress, Map.of());
    }

    public static DiagnosisEvent result(DiagnosisResult r) {
        var m = new LinkedHashMap<String, String>();
        m.put("ticker", r.ticker());
        m.put("tickerName", r.tickerName() != null ? r.tickerName() : "");
        m.put("date", r.date());
        m.put("decision", r.decision().name());
        m.put("confidence", r.confidence().toString());
        m.put("reasoning", r.reasoning());
        m.put("debateSummary", r.debateSummary() != null ? r.debateSummary() : "");
        m.put("analystReportsJson", analystReportsToJson(r));
        m.put("investmentPlan", r.investmentPlan() != null ? r.investmentPlan() : "");
        m.put("tradingPlan", r.tradingPlan() != null ? r.tradingPlan() : "");
        m.put("riskDebateSummary", r.riskDebateSummary() != null ? r.riskDebateSummary() : "");
        m.put("position", r.position() != null ? r.position().toString() : "0");
        // PM decision detail — the auditable parts of the final call
        m.put("keyFactor", r.keyFactor() != null ? r.keyFactor() : "");
        m.put("dissentRuling", r.dissentRuling() != null ? r.dissentRuling() : "");
        m.put("invalidation", r.invalidation() != null ? r.invalidation() : "");
        m.put("confidenceBasis", r.confidenceBasis() != null ? r.confidenceBasis() : "");
        m.put("failedNodes", r.failedNodes() == null ? "" : String.join(",", r.failedNodes()));
        m.put("degraded", String.valueOf(r.degraded()));
        if (r.evidencePack() != null) m.put("evidencePack", r.evidencePack().toJsonString());
        // Stock classification metadata — already injected into the LLM prompts,
        // surfaced here so the UI can label the report with it.
        StockInfo si = r.stockInfo();
        if (si != null) {
            m.put("industry", si.industry() != null ? si.industry() : "");
            m.put("board", si.board() != null ? si.board().label() : "");
            m.put("area", si.area() != null ? si.area() : "");
            m.put("conceptTags", si.conceptTags() != null ? String.join(", ", si.conceptTags()) : "");
        }
        return new DiagnosisEvent("", "result", "诊股完成",
            r.decision().name() + " " + r.position().intValue() + "% (" + r.confidence().intValue() + "%)",
            100, Collections.unmodifiableMap(m));
    }

    private static String analystReportsToJson(DiagnosisResult r) {
        var list = new ArrayList<Map<String, String>>();
        for (var ar : r.analystReports()) {
            var rm = new LinkedHashMap<String, String>();
            rm.put("role", ar.role() != null ? ar.role() : "");
            rm.put("summary", ar.summary() != null ? ar.summary() : "");
            rm.put("sentiment", ar.sentiment() != null ? ar.sentiment() : "");
            list.add(rm);
        }
        return JsonUtils.toJson(list);
    }

    /** Listener invoked as the diagnosis pipeline progresses. */
    @FunctionalInterface
    public interface Listener {
        void onEvent(DiagnosisEvent event);
    }
}
