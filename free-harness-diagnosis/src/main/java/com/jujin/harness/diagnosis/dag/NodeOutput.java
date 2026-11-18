package com.jujin.harness.diagnosis.dag;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bridge between DagNode instances and FlowContext key-value storage.
 * Does not carry content — only writes (from node) and reads (for consumers).
 */
public final class NodeOutput {

    private static final Logger LOG = LoggerFactory.getLogger(NodeOutput.class);

    private NodeOutput() {}

    /** Write node output to FlowContext. Null fields are skipped. */
    public static void put(FlowContext ctx, DagNode n) {
        String s = n.summary();
        if (s != null) ctx.put(DiagnosisKeys.summary(n.node()), s);
        String t = n.sentiment();
        if (t != null) ctx.put(DiagnosisKeys.sentiment(n.node()), t);
        int c = n.confidence();
        if (c >= 0) ctx.put(DiagnosisKeys.confidence(n.node()), c);
    }

    /** Convenience: non-DagNode callers specify summary + sentiment directly. */
    public static void put(FlowContext ctx, String node, String summary, String sentiment) {
        if (summary != null) ctx.put(DiagnosisKeys.summary(node), summary);
        if (sentiment != null) ctx.put(DiagnosisKeys.sentiment(node), sentiment);
    }

    /** Read summary text for any node. */
    public static String output(FlowContext ctx, String node) {
        return ctx.<String>getAs(DiagnosisKeys.summary(node));
    }

    /**
     * 论点压缩视图 — 优先 {@link DiagnosisKeys#THESIS_DIGEST}，缺失时回落全文
     * {@link DiagnosisKeys#THESIS}（block delta 传输层：避免 thesis 全文被下游重复传输）。
     */
    public static String thesisDigest(FlowContext ctx) {
        return thesisDigest(ctx, 0);
    }

    /**
     * 带预算的论点视图：{@code maxChars > 0} 时在其内取摘要；摘要不足则从全文
     * 补齐到该预算（假设提取需要比观察员更完整的论证）。
     */
    public static String thesisDigest(FlowContext ctx, int maxChars) {
        String d = ctx.<String>getAs(DiagnosisKeys.THESIS_DIGEST);
        String full = ctx.<String>getAs(DiagnosisKeys.THESIS);
        String base = d != null && !d.isBlank() ? d : (full != null ? full : "(未生成)");
        if (maxChars <= 0 || base.length() <= maxChars) return base;
        return base.substring(0, maxChars) + "…";
    }

    /** Read sentiment for SSE display. */
    public static String sentiment(FlowContext ctx, String node) {
        return ctx.<String>getAs(DiagnosisKeys.sentiment(node));
    }

    /** Read self-assessed confidence 0-100. */
    public static int confidence(FlowContext ctx, String node) {
        Integer v = ctx.getAs(DiagnosisKeys.confidence(node));
        return v != null ? v : 50;
    }

    /**
     * Safe JSON string extraction with Coercer fallback.
     * Moved from NodeEmitter — used by analysts and debate nodes to
     * extract LLM response fields without crashing on type mismatches.
     */
    public static String nv(JsonObject obj, String key, String def) {
        if (obj == null) return def;
        try {
            String v = obj.getString(key);
            return v != null ? v : def;
        } catch (RuntimeException e) {
            Object raw = obj.get(key);
            String fallback = raw != null ? raw.toString() : def;
            LOG.warn("Coercer fallback key={} rawClass={} rawValue={} fallback={} error={}",
                key, raw != null ? raw.getClass().getSimpleName() : "null", raw, fallback, e.toString());
            return fallback;
        }
    }
}
