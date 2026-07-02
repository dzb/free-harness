package com.jujin.agent.analysis;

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
        if (s != null) ctx.put(n.node() + "_summary", s);
        String t = n.sentiment();
        if (t != null) ctx.put(n.node() + "_sentiment", t);
    }

    /** Convenience: non-DagNode callers specify summary + sentiment directly. */
    public static void put(FlowContext ctx, String node, String summary, String sentiment) {
        if (summary != null) ctx.put(node + "_summary", summary);
        if (sentiment != null) ctx.put(node + "_sentiment", sentiment);
    }

    /** Read summary text for any node. */
    public static String output(FlowContext ctx, String node) {
        return ctx.<String>getAs(node + "_summary");
    }

    /** Read sentiment for SSE display. */
    public static String sentiment(FlowContext ctx, String node) {
        return ctx.<String>getAs(node + "_sentiment");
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
