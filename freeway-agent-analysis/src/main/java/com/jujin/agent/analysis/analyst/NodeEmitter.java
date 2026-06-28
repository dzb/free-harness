package com.jujin.agent.analysis.analyst;

import com.jujin.agent.analysis.DiagnosisEvent;
import com.jujin.agent.analysis.AnalystRegistry;
import com.jujin.agent.analysis.DiagnosisKeys;
import com.jujin.freeway.flow.FlowContext;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Shared SSE emitter for DAG nodes — each analyst creates one, wraps
 * its node name and the FlowContext, then calls start/done/error.
 */
public final class NodeEmitter {

    private static final Map<String, String> NODE_LABELS = buildLabels();

    private static Map<String, String> buildLabels() {
        var m = new LinkedHashMap<String, String>();
        // Analyst labels from AnalystRegistry (single source of truth)
        for (var a : AnalystRegistry.ALL)
            m.put(a.role(), a.label() + "分析");
        // Non-analyst nodes
        m.put("collect", "数据采集");
        m.put("qualityGate", "数据质量门控");
        m.put("manager", "研报综合");
        m.put("plan", "投资计划");
        m.put("trader", "交易方案");
        m.put("pm", "最终决策");
        return Collections.unmodifiableMap(m);
    }

    public static final Map<String, Integer> NODE_PROGRESS = Map.ofEntries(
        Map.entry("collect", 5), Map.entry(DiagnosisKeys.MARKET, 10), Map.entry("fundamentals", 16),
        Map.entry("sentiment", 22), Map.entry("news", 28), Map.entry("policy", 34),
        Map.entry("lockup", 40), Map.entry("hotMoney", 46), Map.entry("qualityGate", 50),
        Map.entry("manager", 56), Map.entry("plan", 64), Map.entry("trader", 72),
        Map.entry("pm", 95)
    );

    private final String node;
    private final FlowContext ctx;

    public NodeEmitter(String node, FlowContext ctx) {
        this.node = node;
        this.ctx = ctx;
    }

    public void start(String message) {
        emit("start", message);
    }

    public void done() {
        emit("done", "");
    }

    public void error(String message) {
        emit("error", message);
    }

    private void emit(String status, String message) {
        DiagnosisEvent.Listener l = ctx.getAs(DiagnosisKeys.LISTENER);
        if (l == null) return;
        String label = getLabel(node);
        int progress = NODE_PROGRESS.getOrDefault(node, 60);
        if ("done".equals(status)) {
            String sentiment = ctx.getAs(DiagnosisKeys.analystSentiment(node));
            String summary = ctx.getAs(DiagnosisKeys.analystSummary(node));
            l.onEvent(DiagnosisEvent.done(node, label, progress,
                sentiment != null ? sentiment : "neutral", summary != null ? summary : ""));
        } else {
            l.onEvent(DiagnosisEvent.start(node, label, progress));
        }
    }

    /** Resolve dynamic debate/risk node labels — used by AnalyseGraph for remaining nodes. */
    public static String getLabel(String node) {
        String l = NODE_LABELS.get(node);
        if (l != null) return l;
        if (node.startsWith("bull")) {
            int r = Integer.parseInt(node.substring(4)) + 1;
            return "多方辩论 R" + r;
        }
        if (node.startsWith("bear")) {
            int r = Integer.parseInt(node.substring(4)) + 1;
            return "空方辩论 R" + r;
        }
        if (node.startsWith("riskAgg")) {
            int r = Integer.parseInt(node.substring(7)) + 1;
            return "激进风险 R" + r;
        }
        if (node.startsWith("riskCon")) {
            int r = Integer.parseInt(node.substring(7)) + 1;
            return "保守风险 R" + r;
        }
        if (node.startsWith("riskNeu")) {
            int r = Integer.parseInt(node.substring(7)) + 1;
            return "中性风险 R" + r;
        }
        return node;
    }

    public static String nv(com.jujin.freeway.commons.json.JsonObject obj, String key, String def) {
        if (obj == null) return def;
        String v = obj.getString(key);
        return v != null ? v : def;
    }
}
