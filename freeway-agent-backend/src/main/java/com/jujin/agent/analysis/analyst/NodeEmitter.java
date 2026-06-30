package com.jujin.agent.analysis.analyst;

import com.jujin.agent.analysis.AnalystRegistry;
import com.jujin.agent.analysis.DiagnosisEvent;
import com.jujin.agent.analysis.KEY;
import com.jujin.agent.data.*;
import com.jujin.freeway.flow.FlowContext;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared SSE emitter for DAG nodes — each analyst creates one, wraps
 * its node name and the FlowContext, then calls start/done/error.
 */
public final class NodeEmitter {

    private static final Logger LOG = LoggerFactory.getLogger(
        NodeEmitter.class
    );
    private static final Map<String, String> NODE_LABELS = buildLabels();

    private static Map<String, String> buildLabels() {
        var m = new LinkedHashMap<String, String>();
        // Analyst labels from AnalystRegistry (single source of truth)
        for (var a : AnalystRegistry.ALL) m.put(a.role(), a.label() + "分析");
        // Non-analyst nodes
        m.put("collect", "数据采集");
        m.put("quality_gate", "数据质量门控");
        m.put("assumptions", "关键假设评估");
        m.put("manager", "研报综合");
        m.put("catalyst", "催化事件探测");
        m.put("neutral_debate", "中立方辩论裁判");
        m.put("observer", "观察员");
        m.put("plan", "投资计划");
        m.put("trader", "交易方案");
        m.put("pm", "最终决策");
        return Collections.unmodifiableMap(m);
    }

    public static final Map<String, Integer> NODE_PROGRESS = buildProgress();

    private static Map<String, Integer> buildProgress() {
        var m = new java.util.LinkedHashMap<String, Integer>();
        m.put("collect", 5);
        m.put(MarketAnalyst.ROLE, 10);
        m.put(FundamentalsAnalyst.ROLE, 16);
        m.put(SentimentAnalyst.ROLE, 22);
        m.put(NewsAnalyst.ROLE, 28);
        m.put(PolicyAnalyst.ROLE, 34);
        m.put(LockupAnalyst.ROLE, 40);
        m.put(HotMoneyAnalyst.ROLE, 46);
        m.put("quality_gate", 50);
        m.put("assumptions", 54);
        m.put("manager", 58);
        m.put("catalyst", 62);
        // Debate rounds: 3 rounds × 2 sides = 6 nodes from 66-71
        int p = 66;
        for (int r = 0; r < 3; r++) {
            m.put("bull-" + r, p++);
            m.put("bear-" + r, p++);
        }
        m.put("neutral_debate", 72);
        m.put("observer", 73);
        m.put("plan", 74);
        m.put("trader", 78);
        // Risk debate: 2 rounds × 3 stances = 6 nodes from 82-87
        p = 82;
        for (int r = 0; r < 2; r++) {
            m.put("risk-agg-" + r, p++);
            m.put("risk-con-" + r, p++);
            m.put("risk-neu-" + r, p++);
        }
        m.put("pm", 95);
        return Collections.unmodifiableMap(m);
    }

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
        DiagnosisEvent.Listener l = ctx.getAs(KEY.LISTENER);
        if (l == null) return;
        String label = getLabel(node);
        int progress = NODE_PROGRESS.getOrDefault(node, 60);
        if ("done".equals(status)) {
            String sentiment = ctx.getAs(sseKey(node, "sentiment"));
            String summary = ctx.getAs(sseKey(node, "summary"));
            l.onEvent(
                DiagnosisEvent.done(
                    node,
                    label,
                    progress,
                    sentiment != null ? sentiment : "neutral",
                    summary != null ? summary : ""
                )
            );
        } else {
            l.onEvent(DiagnosisEvent.start(node, label, progress));
        }
    }

    /** Resolve dynamic debate/risk node labels — used by AnalyseGraph for remaining nodes. */
    public static String getLabel(String node) {
        String l = NODE_LABELS.get(node);
        if (l != null) return l;
        if (node.startsWith("bull-")) {
            int r = Integer.parseInt(node.substring(5)) + 1;
            return "多方辩论 R" + r;
        }
        if (node.startsWith("bear-")) {
            int r = Integer.parseInt(node.substring(5)) + 1;
            return "空方辩论 R" + r;
        }
        if (node.startsWith("risk-agg-")) {
            int r = Integer.parseInt(node.substring(9)) + 1;
            return "激进风险 R" + r;
        }
        if (node.startsWith("risk-con-")) {
            int r = Integer.parseInt(node.substring(9)) + 1;
            return "保守风险 R" + r;
        }
        if (node.startsWith("risk-neu-")) {
            int r = Integer.parseInt(node.substring(9)) + 1;
            return "中性风险 R" + r;
        }
        return node;
    }

    public static String sseKey(String node, String suffix) {
        // Dynamic nodes already have '-' (e.g. "bull-0", "risk-agg-1") → use '-'
        // Static nodes use '_' (e.g. "quality_gate", "collect")
        String sep = node.contains("-") ? "-" : "_";
        return node + sep + suffix;
    }

    public static String nv(
        com.jujin.freeway.commons.json.JsonObject obj,
        String key,
        String def
    ) {
        if (obj == null) return def;
        try {
            String v = obj.getString(key);
            return v != null ? v : def;
        } catch (RuntimeException e) {
            // Freeway Coercer may fail on unexpected types — expose error in output
            Object raw = obj.get(key);
            String fallback = raw != null ? raw.toString() : def;
            LOG.warn(
                "Coercer fallback key={} rawClass={} rawValue={} fallback={} error={}",
                key,
                raw != null ? raw.getClass().getSimpleName() : "null",
                raw,
                fallback,
                e.toString()
            );
            return fallback + "[Coercer异常:" + e.getMessage() + "]";
        }
    }
}
