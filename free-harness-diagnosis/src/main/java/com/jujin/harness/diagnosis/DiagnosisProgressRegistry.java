package com.jujin.harness.diagnosis;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 诊断任务的进程内进度台账（按 runId 区分，按 code 查询）。
 *
 * <p>诊断 DAG 的 {@link DiagnosisEvent.Listener} 按节点发 start/done/error/skipped 事件；
 * 本类把它们聚合成可查询的快照：当前节点、已完成节点、各节点耗时、整体进度、预算/剩余时间、
 * 取消状态。只保存在当前进程，重启丢失；用于回答“现在跑到哪了、是否卡住”。
 *
 * <p>后续清理按容量裁剪（默认保留最近 64 个 run），不无限增长。
 */
public final class DiagnosisProgressRegistry {

    private static final int MAX_RUNS = 64;
    private static final ConcurrentHashMap<String, Run> RUNS = new ConcurrentHashMap<>();
    private static final AtomicLong SEQ = new AtomicLong();
    private static final Object BEGIN_LOCK = new Object();

    private DiagnosisProgressRegistry() {}

    /** 单节点状态。 */
    public static final class NodeState {
        final String node;
        volatile String label = "";
        volatile String status = "running";
        volatile int progress;
        volatile long startedAtMs;
        volatile long finishedAtMs;
        volatile String message = "";

        NodeState(String node) { this.node = node; }

        Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("node", node);
            m.put("label", label);
            m.put("status", status);
            m.put("progress", progress);
            if (startedAtMs > 0) m.put("startedAt", startedAtMs);
            if (finishedAtMs > 0) {
                m.put("finishedAt", finishedAtMs);
                if (startedAtMs > 0) m.put("elapsedMs", finishedAtMs - startedAtMs);
            }
            if (message != null && !message.isBlank()) m.put("message", message);
            return m;
        }
    }

    /** 一次诊断 run 的进度状态。 */
    public static final class Run {
        private final String runId;
        public final String market;
        public final String code;
        public final String style;
        public final String mode;
        public final long startedAtMs;
        private final long timeoutMs;
        private final ConcurrentHashMap<String, NodeState> nodes = new ConcurrentHashMap<>();
        private volatile String state = "running"; // running | cancelling | succeeded | failed | cancelled
        private volatile long finishedAtMs;
        private volatile String error;
        private volatile String currentNodeId;
        private volatile String lastActivity = "";
        private volatile int percent;
        private volatile Thread runnerThread;
        private volatile boolean cancelRequested;

        Run(String runId, String market, String code, String style, String mode, long timeoutMs) {
            this.runId = runId;
            this.market = market;
            this.code = code;
            this.style = style;
            this.mode = mode;
            this.startedAtMs = System.currentTimeMillis();
            this.timeoutMs = timeoutMs > 0 ? timeoutMs : 25L * 60_000L;
        }

        public String runId() { return runId; }
        public String state() { return state; }
        public String error() { return error; }
        public boolean cancelRequested() { return cancelRequested; }
        public boolean active() { return "running".equals(state) || "cancelling".equals(state); }
        public long timeoutMs() { return timeoutMs; }
        public long finishedAtMs() { return finishedAtMs; }

        /** 取消：置标记并中断等待中的 run 线程（DAG 的 future.get 会走 InterruptedException → stop）。 */
        public synchronized boolean requestCancel() {
            if (!active()) return false;
            cancelRequested = true;
            state = "cancelling";
            Thread t = runnerThread;
            if (t != null && t != Thread.currentThread()) t.interrupt();
            return true;
        }

        void bindThread(Thread t) { this.runnerThread = t; }

        void record(DiagnosisEvent e) {
            if (e == null || e.node() == null || e.node().isBlank() || finishedAtMs > 0) return;
            if ("result".equals(e.status())) {
                percent = 100;
                return;
            }
            if ("tool".equals(e.node())) {
                String what = e.label() == null ? "" : e.label();
                if (e.message() != null && !e.message().isBlank()) what += " " + e.message();
                lastActivity = what;
                return;
            }
            NodeState n = nodes.computeIfAbsent(e.node(), NodeState::new);
            if (e.label() != null && !e.label().isBlank()) n.label = e.label();
            n.progress = e.progress();
            if (e.progress() > percent) percent = e.progress();
            if ("start".equals(e.status())) {
                if (n.startedAtMs == 0) n.startedAtMs = System.currentTimeMillis();
                n.status = "running";
                currentNodeId = e.node();
            } else if ("done".equals(e.status())) {
                if (n.startedAtMs == 0) n.startedAtMs = System.currentTimeMillis();
                n.status = "done";
                n.finishedAtMs = System.currentTimeMillis();
                if (e.node().equals(currentNodeId)) currentNodeId = null;
            } else if ("error".equals(e.status())) {
                if (n.startedAtMs == 0) n.startedAtMs = System.currentTimeMillis();
                n.status = "error";
                n.finishedAtMs = System.currentTimeMillis();
                n.message = e.message() == null ? "" : e.message();
                if (e.node().equals(currentNodeId)) currentNodeId = null;
            } else if ("skipped".equals(e.status())) {
                if (n.startedAtMs == 0) n.startedAtMs = System.currentTimeMillis();
                n.status = "skipped";
                n.finishedAtMs = System.currentTimeMillis();
                n.message = e.message() == null ? "" : e.message();
                if (e.node().equals(currentNodeId)) currentNodeId = null;
            }
        }

        synchronized void finish(String finalState, String err) {
            if (!active()) return;
            this.state = finalState;
            this.error = err;
            this.finishedAtMs = System.currentTimeMillis();
            this.currentNodeId = null;
        }

        Map<String, Object> toMap() {
            var m = new LinkedHashMap<String, Object>();
            m.put("runId", runId);
            m.put("code", code);
            m.put("market", market);
            m.put("style", style);
            m.put("mode", mode);
            m.put("state", state);
            m.put("startedAt", startedAtMs);
            if (finishedAtMs > 0) m.put("finishedAt", finishedAtMs);
            m.put("elapsedMs", elapsedMs());
            m.put("timeoutMs", timeoutMs);
            m.put("remainingMs", active() ? Math.max(0, timeoutMs - elapsedMs()) : 0L);
            m.put("percent", percent);
            m.put("cancelRequested", cancelRequested);
            int done = 0;
            var nodeList = new ArrayList<Map<String, Object>>();
            for (NodeState n : nodes.values()) {
                if (!"running".equals(n.status)) done++;
                nodeList.add(n.toMap());
            }
            nodeList.sort(Comparator.comparingLong(o -> {
                Object st = o.get("startedAt");
                return st instanceof Number n ? n.longValue() : 0L;
            }));
            m.put("completedNodes", done);
            m.put("nodeCount", nodeList.size());
            m.put("nodes", nodeList);
            if (currentNodeId != null) {
                NodeState cur = nodes.get(currentNodeId);
                if (cur != null) m.put("currentNode", cur.toMap());
            }
            if (lastActivity != null && !lastActivity.isBlank()) m.put("lastActivity", lastActivity);
            if (error != null && !error.isBlank()) m.put("error", error);
            return m;
        }

        long elapsedMs() {
            long end = finishedAtMs > 0 ? finishedAtMs : System.currentTimeMillis();
            return Math.max(0, end - startedAtMs);
        }

        public Map<String, Object> snapshot() { return toMap(); }
    }

    /**
     * Single-flight + progress in one registry. Returns null when an active run with
     * the same (market, code, style, mode) exists. Other combinations can run in
     * parallel (same code/other mode, same code/other style).
     */
    public static Run tryBegin(String market, String code, String style, String mode,
                               long timeoutMs) {
        synchronized (BEGIN_LOCK) {
            if (activeRun(market, code, style, mode) != null) return null;
            return begin(market, code, style, mode, timeoutMs);
        }
    }

    /** Active run for the exact single-flight key, or null. */
    public static Run activeRun(String market, String code, String style, String mode) {
        for (Run r : RUNS.values()) {
            if (r.active() && r.market.equals(market) && r.code.equals(code)
                    && r.style.equals(style) && r.mode.equals(mode)) return r;
        }
        return null;
    }

    /** Begin a progress record (unconditional; callers needing single-flight use tryBegin). */
    public static Run begin(String market, String code, String style, String mode, long timeoutMs) {
        synchronized (BEGIN_LOCK) {
            prune();
            String runId = "dr-" + SEQ.incrementAndGet() + "-" + Long.toString(System.currentTimeMillis(), 36);
            var run = new Run(runId, market, code, style, mode, timeoutMs);
            RUNS.put(runId, run);
            return run;
        }
    }

    public static void bindThread(Run run) { if (run != null) run.bindThread(Thread.currentThread()); }

    public static void record(Run run, DiagnosisEvent e) { if (run != null) run.record(e); }

    public static void finish(Run run, String state, String error) {
        if (run != null) run.finish(state, error);
    }

    /** 某 code 的所有 run 快照（新→旧）。 */
    public static List<Map<String, Object>> snapshotsForCode(String code) {
        if (code == null) return List.of();
        return RUNS.values().stream()
            .filter(r -> code.equals(r.code))
            .sorted(Comparator.comparingLong((Run r) -> r.startedAtMs).reversed())
            .map(Run::toMap).toList();
    }

    public static List<Run> runsForCode(String code) {
        if (code == null) return List.of();
        return RUNS.values().stream()
            .filter(r -> code.equals(r.code))
            .sorted(Comparator.comparingLong((Run r) -> r.startedAtMs).reversed())
            .toList();
    }

    /** 该 code 最近一次 run（含成功/失败/取消历史）；无则 null。 */
    public static Run latestForCode(String code) {
        var list = runsForCode(code);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 取消该 code 的活跃 run；mode 非空时只取消该 mode。返回被请求取消的 run 列表。 */
    public static List<Run> cancelForCode(String code, String mode) {
        var out = new ArrayList<Run>();
        for (Run r : runsForCode(code)) {
            if (!r.active()) continue;
            if (mode != null && !mode.isBlank() && !mode.equalsIgnoreCase(r.mode)) continue;
            if (r.requestCancel()) out.add(r);
        }
        return out;
    }

    /** Count currently active runs (finished snapshots are retained for query). */
    public static int activeCount() {
        return (int) RUNS.values().stream().filter(Run::active).count();
    }

    public static void resetForTests() {
        RUNS.clear();
        SEQ.set(0);
    }

    private static void prune() {
        if (RUNS.size() < MAX_RUNS) return;
        var finished = RUNS.values().stream()
            .filter(r -> !r.active())
            .sorted(Comparator.comparingLong((Run r) -> r.startedAtMs))
            .toList();
        for (Run r : finished) {
            if (RUNS.size() < MAX_RUNS) break;
            RUNS.remove(r.runId);
        }
    }
}
