package com.jujin.harness.app.diagnosis;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 批量分析进度台账（{@code batch_analyze} → {@code get_batch_status}）。
 *
 * <p>每市场最多一个批次（{@code start} 原子领取）；状态只在内存里——批次的真结果落
 * {@code JsonlDiagnosisStore}，这里只回答"跑到哪了"。
 */
public final class BatchAnalyzeTracker {

    /** 回传的最近结果条数上限（工具返回体积）。 */
    static final int MAX_LAST_RESULTS = 10;

    /** 一个批次的进度（并发更新，读快照加锁拷贝）。 */
    public static final class Batch {
        private String market;
        private String mode;
        private boolean force;
        private int total;
        private int done;
        private int errors;
        private int skippedInFlight;
        private int skippedToday;
        private long startedAt;
        private long updatedAt;
        private Long finishedAt;
        private boolean running;
        private final Deque<Map<String, Object>> lastResults = new ArrayDeque<>();

        public String market() { return market; }
        public int total() { return total; }
        public int done() { return done; }
        public int errors() { return errors; }
        public boolean running() { return running; }
    }

    private final Map<String, Batch> byMarket = new ConcurrentHashMap<>();

    private Batch fresh(String market, String mode, boolean force, int total, int skippedToday) {
        var b = new Batch();
        b.market = market;
        b.mode = mode;
        b.force = force;
        b.total = total;
        b.skippedToday = skippedToday;
        b.startedAt = System.currentTimeMillis();
        b.updatedAt = b.startedAt;
        b.running = true;
        return b;
    }

    /**
     * 领取某市场的批次执行权。
     *
     * @return 新建的批次；该市场已有批次在跑 → null（调用方返回"进行中"）
     */
    public Batch start(String market, String mode, boolean force, int total, int skippedToday) {
        var candidate = fresh(market, mode, force, total, skippedToday);
        var existing = byMarket.compute(market, (k, old) -> {
            if (old != null && old.running) return old;   // 已有在跑：保持原样
            return candidate;
        });
        return existing == candidate ? candidate : null;
    }

    /** 记录一条成功结果（保持最新在前，上限 {@value #MAX_LAST_RESULTS}）。 */
    public void record(Batch batch, String code, String decision, Object confidence) {
        synchronized (batch) {
            var row = new LinkedHashMap<String, Object>();
            row.put("code", code);
            row.put("decision", decision);
            row.put("confidence", confidence);
            batch.lastResults.addFirst(row);
            while (batch.lastResults.size() > MAX_LAST_RESULTS) batch.lastResults.removeLast();
            batch.done++;
            batch.updatedAt = System.currentTimeMillis();
        }
    }

    /** 记录一条失败（诊断抛异常），计入 errors。 */
    public void recordError(Batch batch, String code, String message) {
        synchronized (batch) {
            var row = new LinkedHashMap<String, Object>();
            row.put("code", code);
            row.put("error", message);
            batch.lastResults.addFirst(row);
            while (batch.lastResults.size() > MAX_LAST_RESULTS) batch.lastResults.removeLast();
            batch.errors++;
            batch.done++;
            batch.updatedAt = System.currentTimeMillis();
        }
    }

    /** 记录一次在途跳过（同代码已有诊断在跑——不算失败）。 */
    public void recordInFlight(Batch batch, String code) {
        synchronized (batch) {
            batch.skippedInFlight++;
            batch.done++;
            batch.updatedAt = System.currentTimeMillis();
        }
    }

    /** 批次结束（正常/异常都调）。 */
    public void finish(Batch batch) {
        synchronized (batch) {
            batch.running = false;
            batch.finishedAt = System.currentTimeMillis();
            batch.updatedAt = batch.finishedAt;
        }
    }

    /** 某市场最近一个批次（从未发起 → null）。 */
    public Batch get(String market) {
        return byMarket.get(market);
    }

    /** 测试/运维：清空（容器级单例，测试隔离用）。 */
    public void clear() {
        byMarket.clear();
    }

    /** 状态载荷（{@code get_batch_status} 的返回形状）。 */
    public Map<String, Object> snapshot(String market) {
        var b = byMarket.get(market);
        var out = new LinkedHashMap<String, Object>();
        out.put("market", market);
        if (b == null) {
            out.put("running", false);
            out.put("hint", "没有批量分析记录；可用 batch_analyze 发起");
            return out;
        }
        synchronized (b) {
            out.put("running", b.running);
            out.put("mode", b.mode);
            out.put("force", b.force);
            out.put("done", b.done);
            out.put("total", b.total);
            out.put("errors", b.errors);
            out.put("skippedInFlight", b.skippedInFlight);
            out.put("skippedToday", b.skippedToday);
            out.put("startedAt", b.startedAt);
            out.put("updatedAt", b.updatedAt);
            out.put("finishedAt", b.finishedAt);
            out.put("lastResults", new ArrayList<>(b.lastResults));
        }
        return out;
    }

    /** 观察用：当前是否该市场在跑。 */
    public boolean running(String market) {
        var b = byMarket.get(market);
        return b != null && b.running;
    }

    /** 已发起的市场（测试断言用）。 */
    public List<String> markets() {
        return List.copyOf(byMarket.keySet());
    }
}
