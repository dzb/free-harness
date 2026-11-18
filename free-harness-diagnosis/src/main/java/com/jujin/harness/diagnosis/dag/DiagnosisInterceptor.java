package com.jujin.harness.diagnosis.dag;
import com.jujin.harness.diagnosis.role.RoleCatalog;

import com.jujin.harness.diagnosis.role.AnalystRegistry;
import com.jujin.harness.diagnosis.DiagnosisEvent;
import com.jujin.freeway.flow.*;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;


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
        // 角色类：id 与显示名来自 RoleCatalog（唯一 id 真源）——SSE 展示名 = 角色意义 + 动作后缀
        for (var a : com.jujin.harness.diagnosis.role.AnalystRegistry.ALL)
            m.put(a.role(), a.label() + "分析");
        m.put(com.jujin.harness.diagnosis.role.RoleCatalog.ID_MANAGER, "研报综合");
        m.put(com.jujin.harness.diagnosis.role.RoleCatalog.ID_ASSUMPTIONS, "关键假设评估");
        m.put(com.jujin.harness.diagnosis.role.RoleCatalog.ID_OBSERVER, "观察员");
        m.put(com.jujin.harness.diagnosis.role.RoleCatalog.ID_CATALYST, "催化事件探测");
        m.put(com.jujin.harness.diagnosis.role.RoleCatalog.ID_PLAN, "投资计划");
        m.put(com.jujin.harness.diagnosis.role.RoleCatalog.ID_TRADER, "交易方案");
        m.put(com.jujin.harness.diagnosis.role.RoleCatalog.ID_PM, "最终决策");
        // 流程节点（无角色身份）
        m.put(com.jujin.harness.diagnosis.role.RoleCatalog.NODE_COLLECT, "数据采集");
        m.put(com.jujin.harness.diagnosis.role.RoleCatalog.NODE_QUALITY_GATE, "数据质量门控");
        m.put(com.jujin.harness.diagnosis.role.RoleCatalog.NODE_NEUTRAL_DEBATE, "中立方辩论裁判");
        m.put(com.jujin.harness.diagnosis.role.RoleCatalog.NODE_COMPLETENESS, "信息完整性校验");
        return Collections.unmodifiableMap(m);
    }

    /** 只读节点动作名视图（RoleCatalogTest 一致性钉住用；SSE 展示层真源）。 */
    public static java.util.Map<String, String> nodeLabels() {
        return NODE_LABELS;
    }

    /* ── Progress ──────────────────────────────────────────────── */
    /**
     * Progress is owned by {@code Node.meta.progress} in the graph definition —
     * that map is the single source of truth so the bar cannot drift from the DAG.
     * This fallback only covers nodes that carry no meta (none today; kept for
     * defensive use with dynamic nodes).
     */
    private static final int DEFAULT_PROGRESS = 60;

    /* ── FlowInterceptor implementation ────────────────────────── */

    @Override
    public void onNodeStart(FlowContext ctx, Node node) {
        DiagnosisEvent.Listener listener = ctx.getAs(DiagnosisKeys.LISTENER);
        if (listener == null) return;
        if (isStructural(node)) return;

        String nodeId = node.id();
        String label = resolveLabel(node);
        int progress = resolveProgress(node);
        emit(ctx, listener, DiagnosisEvent.start(nodeId, label, progress));
    }

    /** listener 抛断连异常时先停整条分支树（stop 是 run 级的），再向上冒泡。 */
    private static void emit(FlowContext ctx, DiagnosisEvent.Listener listener, DiagnosisEvent e) {
        try {
            listener.onEvent(e);
        } catch (com.jujin.harness.diagnosis.ClientGoneException gone) {
            ctx.stop();
            throw gone;
        }
    }

    @Override
    public void onNodeEnd(FlowContext ctx, Node node) {
        DiagnosisEvent.Listener listener = ctx.getAs(DiagnosisKeys.LISTENER);
        if (listener == null) return;
        if (isStructural(node)) return;

        String nodeId = node.id();
        String label = resolveLabel(node);
        int progress = resolveProgress(node);

        // Check for error stored by the node's catch block.
        // 裁剪/市场不支持的"跳过"标记改发 skipped 状态（审计 3.5：旧实现红绿语义倒置 —
        // 旧实现里"裁剪/不支持"的跳过被记成红色，而真失败的辩论轮反而全绿）。
        String errorMsg = ctx.getAs("error_" + nodeId);
        if (errorMsg != null) {
            if ("跳过".equals(errorMsg) || errorMsg.startsWith("浅度模式跳过")) {
                emit(ctx, listener, new DiagnosisEvent(nodeId, "skipped", label, errorMsg,
                    progress, java.util.Map.of()));
            } else {
                emit(ctx, listener, DiagnosisEvent.error(nodeId, label, progress, errorMsg));
            }
            return;
        }

        // Normal completion: read output from FlowContext
        String summary = NodeOutput.output(ctx, nodeId);
        String sentiment = NodeOutput.sentiment(ctx, nodeId);
        emit(ctx, listener, DiagnosisEvent.done(nodeId, label, progress,
            sentiment != null ? sentiment : "neutral",
            summary != null ? summary : ""));
    }

    /* ── Resolution helpers ─────────────────────────────────────── */

    /** Skip structural / gateway nodes that have no business logic. */
    private static boolean isStructural(Node node) {
        return switch (node.type()) {
            case START, END, EXCLUSIVE, INCLUSIVE, PARALLEL, LOOP -> true;
            default -> false;
        };
    }

    /** Resolve display label: prefer Node.title (from v2 GraphSpec), fallback to static map. */
    public static String resolveLabel(Node node) {
        String title = node.title();
        if (title != null && !title.isBlank()) return title;
        return getLabel(node.id());
    }

    /** Resolve progress: prefer Node.meta.progress (from v2 GraphSpec), fallback to default. */
    public static int resolveProgress(Node node) {
        String prog = String.valueOf(node.metadata("progress"));
        if (prog != null) {
            try { return Integer.parseInt(prog); } catch (NumberFormatException ignored) {}
        }
        return DEFAULT_PROGRESS;
    }

    /**
     * Dynamic label resolution for debate/risk round nodes.
     * Used as fallback when Node.title is not set.
     */
    public static String getLabel(String node) {
        String l = NODE_LABELS.get(node);
        if (l != null) return l;
        if (node.startsWith("debate_bull_")) {
            int r = Integer.parseInt(node.substring("debate_bull_".length())) + 1;
            return "多方辩论 R" + r;
        }
        if (node.startsWith("debate_bear_")) {
            int r = Integer.parseInt(node.substring("debate_bear_".length())) + 1;
            return "空方辩论 R" + r;
        }
        if (node.startsWith("risk_round_")) {
            int r = Integer.parseInt(node.substring("risk_round_".length())) + 1;
            return "风险辩论 R" + r;
        }
        return node;
    }
}
