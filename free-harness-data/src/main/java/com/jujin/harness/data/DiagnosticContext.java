package com.jujin.harness.data;

import java.util.UUID;
import org.slf4j.MDC;


/**
 * Diagnostic context — manages MDC (Mapped Diagnostic Context) for structured logging.
 *
 * <p>Uses SLF4J MDC API backed by Freeway's JULMDCAdapter. Sets thread-local context
 * that appears in all log statements within the scope, enabling full-chain tracing
 * of a single diagnosis across 24 DAG nodes.
 *
 * <p>Usage:
 * <pre>
 * DiagnosticContext.set("600519", "CN");
 * try {
 *     LOG.info("Starting diagnosis");  // Logs with [code=600519 diagId=abc-123]
 *     // ... diagnosis logic
 * } finally {
 *     DiagnosticContext.clear();
 * }
 * </pre>
 *
 * <p><b>Log format</b>: Freeway's JULConsoleFormatter includes MDC automatically.
 * Example output:
 * <pre>
 * 15:30:45.123 INFO  [code=600519 market=CN diagId=abc-123] AnalyseGraph - Starting diagnosis
 * </pre>
 *
 * <p><b>File logging</b>: Enable with {@code -Dfreeway.log.file=~/.free-harness/logs/harness.log}
 */
public final class DiagnosticContext {

    private DiagnosticContext() {}

    /**
     * Set diagnostic context for the current thread.
     * Generates a unique diagnosisId for tracing this diagnosis across the DAG.
     *
     * @param code stock code
     * @param market market (CN/US/HK)
     */
    public static void set(String code, String market) {
        String diagId = UUID.randomUUID().toString().substring(0, 8);
        MDC.put("code", code);
        MDC.put("market", market);
        MDC.put("diagId", diagId);
    }

    /**
     * Set diagnostic context with an existing diagnosisId.
     * Used when resuming from checkpoint or for sub-tasks.
     */
    public static void set(String code, String market, String diagnosisId) {
        MDC.put("code", code);
        MDC.put("market", market);
        MDC.put("diagId", diagnosisId);
    }

    /** MDC 快照 — 跨线程传播用（FlowDriver executor 包装）。 */
    public static java.util.Map<String, String> snapshot() {
        return MDC.getCopyOfContextMap();
    }

    /** 在子线程恢复父线程 MDC 快照（null = 清空）。JULMDCAdapter 显式支持该模式。 */
    public static void restore(java.util.Map<String, String> ctxMap) {
        if (ctxMap == null) MDC.clear();
        else MDC.setContextMap(ctxMap);
    }

    /**
     * Get the current diagnosisId, or null if not set.
     */
    public static String getDiagnosisId() {
        return MDC.get("diagId");
    }

    /**
     * Get the current stock code, or null if not set.
     */
    public static String getCode() {
        return MDC.get("code");
    }

    /**
     * Get the current market, or null if not set.
     */
    public static String getMarket() {
        return MDC.get("market");
    }

    /**
     * Clear all diagnostic context from the current thread.
     * Must be called in a finally block to avoid leaking context to thread pool threads.
     */
    public static void clear() {
        MDC.remove("code");
        MDC.remove("market");
        MDC.remove("diagId");
    }

    /**
     * Run a task with diagnostic context, automatically clearing after completion.
     *
     * @param code stock code
     * @param market market
     * @param task the task to run
     */
    public static void run(String code, String market, Runnable task) {
        set(code, market);
        try {
            task.run();
        } finally {
            clear();
        }
    }

    /**
     * Add a custom key-value pair to MDC.
     * Useful for adding extra context like node name, phase, etc.
     */
    public static void put(String key, String value) {
        if (value != null) {
            MDC.put(key, value);
        }
    }

    /**
     * Remove a custom key from MDC.
     */
    public static void remove(String key) {
        MDC.remove(key);
    }
}
