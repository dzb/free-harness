package com.jujin.agent.analyst;

/**
 * Every DAG node — analyst or not — produces a text output consumed by downstream LLMs.
 * Sentiment is optional, used only for SSE display.
 */
public interface DagNode {
    String node();       // FlowContext key
    String summary();    // output text for LLM consumers
    default String sentiment() { return null; }
    /** Self-assessed confidence 0-100, or -1 if not applicable. */
    default int confidence() { return -1; }
}
