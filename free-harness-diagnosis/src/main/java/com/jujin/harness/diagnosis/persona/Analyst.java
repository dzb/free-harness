package com.jujin.harness.diagnosis.persona;

import com.jujin.harness.diagnosis.dag.DagNode;
import com.jujin.freeway.flow.FlowContext;

/** A single node in the diagnosis DAG. Reads from FlowContext, writes results back. */
public interface Analyst extends DagNode {
    void analyze(FlowContext ctx);

    /** DAG node name, e.g. "market", "sentiment". */
    String role();

    /** Human-readable label, e.g. "技术面", "情绪". */
    String label();

    @Override default String node() { return role(); }
}
