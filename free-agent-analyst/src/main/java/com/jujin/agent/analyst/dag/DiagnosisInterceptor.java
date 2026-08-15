package com.jujin.agent.analyst.dag;

import com.jujin.freeway.flow.*;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import com.jujin.agent.analyst.AnalystRegistry;
import com.jujin.agent.analyst.DiagnosisEvent;
import com.jujin.agent.analyst.dag.KEY;
import com.jujin.agent.analyst.dag.NodeOutput;
import com.jujin.agent.analyst.analyst.AnalystFundamentals;
import com.jujin.agent.analyst.analyst.AnalystHotMoney;
import com.jujin.agent.analyst.analyst.AnalystLockup;
import com.jujin.agent.analyst.analyst.AnalystMarket;
import com.jujin.agent.analyst.analyst.AnalystNews;
import com.jujin.agent.analyst.analyst.AnalystPolicy;
import com.jujin.agent.analyst.analyst.AnalystSentiment;
import com.jujin.agent.analyst.dag.DiagnosisInterceptor;

/**
 * Centralized SSE event emitter via Freeway 1.3.1 {@link FlowInterceptor}.
 *
 * <p>Replaces the 45 scattered {@code emit()} call sites across 15 files with
 * two hook points — {@link #onNodeStart} and {@link #onNodeEnd} — that the
 * engine calls for every node in the DAG.
 *
 * <h3>Error detection</h3>
 * When a node fails, it stores {@code ctx.put("error_" + nodeId, message)}
 * instead of calling {@code emit.error()}. The interceptor checks for this key
 * in {@code onNodeEnd} and emits a proper error event.
 *
 * <h3>Metadata resolution</h3>
 * Labels and progress values are read from {@code Node.title} and
 * {@code Node.meta} when available (set via {@code GraphSpec}). Static maps
 * provide fallbacks for dynamic nodes (debate/risk rounds) and backward
 * compatibility.
 */
public final class DiagnosisInterceptor implements FlowInterceptor {

    /* ── Fallback label map ────────────────────────────────────── */
    private static final Map<String, String> NODE_LABELS = buildLabels();

    private static Map<String, String> buildLabels() {
        var m = new LinkedHashMap<String, String>();
        for (var a : AnalystRegistry.ALL) m.put(a.role(), a.label() + "分析");
        m.put("collect", "数据采集");
        m.put("quality_gate", "数据质量门控");
        m.put("assumptions", "关键假设评估");
        m.put("manager", "研报综合");
        m.put("catalyst", "催化事件探测");
        m.put("neutral_debate", "中立方辩论裁判");
        m.put("observer", "观察员");
        m.put("completeness", "信息完整性校验");
        m.put("plan", "投资计划");
        m.put("trader", "交易方案");
        m.put("pm", "最终决策");
        return Collections.unmodifiableMap(m);
    }

    /* ── Fallback progress map ─────────────────────────────────── */
    public static final Map<String, Integer> NODE_PROGRESS = buildProgress();

    private static Map<String, Integer> buildProgress() {
        var m = new LinkedHashMap<String, Integer>();
        m.put("collect", 5);
        m.put(AnalystMarket.ROLE, 10);
        m.put(AnalystFundamentals.ROLE, 16);
        m.put(AnalystSentiment.ROLE, 22);
        m.put(AnalystNews.ROLE, 28);
        m.put(AnalystPolicy.ROLE, 34);
        m.put(AnalystLockup.ROLE, 40);
        m.put(AnalystHotMoney.ROLE, 46);
        m.put("quality_gate", 50);
        m.put("assumptions", 54);
        m.put("manager", 58);
        m.put("catalyst", 62);
        int p = 66;
        for (int r = 0; r < 3; r++) {
            m.put("bull_" + r, p++);
            m.put("bear_" + r, p++);
        }
        m.put("neutral_debate", 72);
        m.put("observer", 73);
        m.put("completeness", 93);
        m.put("plan", 74);
        m.put("trader", 78);
        p = 82;
        for (int r = 0; r < 2; r++) {
            m.put("risk_agg_" + r, p++);
            m.put("risk_con_" + r, p++);
            m.put("risk_neu_" + r, p++);
        }
        m.put("pm", 95);
        return Collections.unmodifiableMap(m);
    }

    /* ── FlowInterceptor implementation ────────────────────────── */

    @Override
    public void onNodeStart(FlowContext ctx, Node node) {
        DiagnosisEvent.Listener listener = ctx.getAs(KEY.LISTENER);
        if (listener == null) return;
        if (isStructural(node)) return;

        String nodeId = node.getId();
        String label = resolveLabel(node);
        int progress = resolveProgress(node);
        listener.onEvent(DiagnosisEvent.start(nodeId, label, progress));
    }

    @Override
    public void onNodeEnd(FlowContext ctx, Node node) {
        DiagnosisEvent.Listener listener = ctx.getAs(KEY.LISTENER);
        if (listener == null) return;
        if (isStructural(node)) return;

        String nodeId = node.getId();
        String label = resolveLabel(node);
        int progress = resolveProgress(node);

        // Check for error stored by the node's catch block
        String errorMsg = ctx.getAs("error_" + nodeId);
        if (errorMsg != null) {
            listener.onEvent(DiagnosisEvent.error(nodeId, label, progress, errorMsg));
            return;
        }

        // Normal completion: read output from FlowContext
        String summary = NodeOutput.output(ctx, nodeId);
        String sentiment = NodeOutput.sentiment(ctx, nodeId);
        listener.onEvent(DiagnosisEvent.done(nodeId, label, progress,
            sentiment != null ? sentiment : "neutral",
            summary != null ? summary : ""));
    }

    /* ── Resolution helpers ─────────────────────────────────────── */

    /** Skip structural / gateway nodes that have no business logic. */
    private static boolean isStructural(Node node) {
        return switch (node.getType()) {
            case START, END, EXCLUSIVE, INCLUSIVE, PARALLEL, LOOP -> true;
            default -> false;
        };
    }

    /** Resolve display label: prefer Node.title (from v2 GraphSpec), fallback to static map. */
    public static String resolveLabel(Node node) {
        String title = node.getTitle();
        if (title != null && !title.isBlank()) return title;
        return getLabel(node.getId());
    }

    /** Resolve progress: prefer Node.meta.progress (from v2 GraphSpec), fallback to static map. */
    public static int resolveProgress(Node node) {
        String prog = node.getMetaAsString("progress");
        if (prog != null) {
            try { return Integer.parseInt(prog); } catch (NumberFormatException ignored) {}
        }
        return NODE_PROGRESS.getOrDefault(node.getId(), 60);
    }

    /**
     * Dynamic label resolution for debate/risk round nodes.
     * Used as fallback when Node.title is not set.
     */
    public static String getLabel(String node) {
        String l = NODE_LABELS.get(node);
        if (l != null) return l;
        if (node.startsWith("bull_")) {
            int r = Integer.parseInt(node.substring(5)) + 1;
            return "多方辩论 R" + r;
        }
        if (node.startsWith("bear_")) {
            int r = Integer.parseInt(node.substring(5)) + 1;
            return "空方辩论 R" + r;
        }
        if (node.startsWith("risk_agg_")) {
            int r = Integer.parseInt(node.substring(9)) + 1;
            return "激进风险 R" + r;
        }
        if (node.startsWith("risk_con_")) {
            int r = Integer.parseInt(node.substring(9)) + 1;
            return "保守风险 R" + r;
        }
        if (node.startsWith("risk_neu_")) {
            int r = Integer.parseInt(node.substring(9)) + 1;
            return "中性风险 R" + r;
        }
        return node;
    }
}
