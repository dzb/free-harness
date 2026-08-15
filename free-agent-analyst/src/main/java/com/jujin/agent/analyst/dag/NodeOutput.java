package com.jujin.agent.analyst.dag;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.flow.FlowContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.jujin.agent.analyst.dag.DagNode;
import com.jujin.agent.analyst.dag.KEY;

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
        if (s != null) ctx.put(KEY.summary(n.node()), s);
        String t = n.sentiment();
        if (t != null) ctx.put(KEY.sentiment(n.node()), t);
        int c = n.confidence();
        if (c >= 0) ctx.put(KEY.confidence(n.node()), c);
    }

    /** Convenience: non-DagNode callers specify summary + sentiment directly. */
    public static void put(FlowContext ctx, String node, String summary, String sentiment) {
        if (summary != null) ctx.put(KEY.summary(node), summary);
        if (sentiment != null) ctx.put(KEY.sentiment(node), sentiment);
    }

    /** Read summary text for any node. */
    public static String output(FlowContext ctx, String node) {
        return ctx.<String>getAs(KEY.summary(node));
    }

    /** Read sentiment for SSE display. */
    public static String sentiment(FlowContext ctx, String node) {
        return ctx.<String>getAs(KEY.sentiment(node));
    }

    /** Read self-assessed confidence 0-100. */
    public static int confidence(FlowContext ctx, String node) {
        Integer v = ctx.getAs(KEY.confidence(node));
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
