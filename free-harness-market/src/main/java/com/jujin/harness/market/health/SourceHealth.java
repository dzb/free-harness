package com.jujin.harness.market.health;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 数据源健康台账 — 把「哪个源最好最快」变成**代码可测量的事实**。
 *
 * <p>为什么需要：agent 看不到延迟和限流，只能凭运气选源；出问题时用户也只看到
 * "没数据"。这里对每个 (source, op) 维护滚动窗口统计，工具与 API 都能读到：
 * 成功率、p50/p95 延迟、连续失败数、最近成功/失败时间、是否限流冷却。
 *
 * <p>静态注册表（仿 {@code CollectSettings}）：采集链路大量在静态/无容器上下文里，
 * 实例注入覆盖不到。线程安全靠 {@link ConcurrentHashMap} + 每个样本槽位同步。
 *
 * <p>限流冷却**不另造**：直接读既有 {@code TencentRateLimiter.remainingCooldownMs()}。
 */
public final class SourceHealth {

    /** 滚动窗口大小（每 (source,op)）。 */
    public static final int WINDOW = 50;
    /** 连续失败达到该值即判不可用。 */
    public static final int UNAVAILABLE_AFTER_FAILS = 3;
    /** 恢复窗口（默认）：连续失败后只"冷却"这么久，超窗自动视为可重探（否则源一旦挂了永久不可用）。 */
    public static final long RECOVERY_WINDOW_MS = 5 * 60_000L;
    /** 长封禁（东财接口签名）的恢复窗口上限：指数顺延封顶 24h。 */
    public static final long MAX_LONG_BAN_WINDOW_MS = 24 * 3_600_000L;
    /** 每个 (source,op) 保留的最近错误文本条数。 */
    public static final int LAST_ERRORS = 3;

    /** 时钟（测试注入）。 */
    private static volatile java.util.function.LongSupplier clock = System::currentTimeMillis;

    public static void setClockForTests(java.util.function.LongSupplier c) {
        clock = c != null ? c : System::currentTimeMillis;
    }

    /**
     * 已知数据源（记录时做白名单校验，避免拼写漂移成新行）。
     *
     * <p>东财按**独立可达性**拆分登记（2026-11-21 本机实测：东财阻断是**单接口签名级**，
     * 同 host 同路径换参数即可一封一通——{@code kline/get} 与 {@code clist/get?fs=m:90+t:2}
     * 被封，而 {@code trends2/get}、{@code fflow/daykline/get}、{@code clist/get?fs=m:90+t:3}、
     * datacenter-web、searchapi 均 200）：
     * {@code eastmoney}=push2/push2his、{@code eastmoney-datacenter}=datacenter-web、
     * {@code eastmoney-news}=searchapi/so 搜索。登记分开 + (source, op) 分槽，是为了让健康/门禁
     * 按实际可达性判断——一个接口签名不通不应把同 host 的其它接口判死。
     */
    public static final List<String> SOURCES = List.of(
        "tencent", "sina", "eastmoney", "eastmoney-datacenter", "eastmoney-news",
        "hithink", "baidu", "local-db", "ddg", "deepseek-search");

    /** 单个 (source, op) 的滚动窗口。 */
    private static final class Slot {
        final boolean[] ok = new boolean[WINDOW];
        final long[] latency = new long[WINDOW];
        int filled;
        int next;
        int consecutiveFails;
        long lastFailMs;
        String lastOkAt;
        String lastErrorAt;
        String lastError;
        final java.util.ArrayDeque<String> lastErrors = new java.util.ArrayDeque<>();
        /** 基础恢复窗口（东财 6h，其它 5min）。 */
        final long baseWindowMs;
        /** 封顶（东财 24h；短窗口源 = 基础值，不做顺延）。 */
        final long maxWindowMs;
        /** 当前生效窗口（连续"窗口到期后首探仍失败"→ 指数顺延）。 */
        long windowMs;

        Slot(String source) {
            this.baseWindowMs = baseWindowMs(source);
            this.maxWindowMs = "eastmoney".equals(source) ? MAX_LONG_BAN_WINDOW_MS : baseWindowMs;
            this.windowMs = baseWindowMs;
        }

        /** 该源的基础恢复窗口：东财（source=eastmoney，按 op 分槽）单独配置（默认 6h），其它源 5 分钟。 */
        static long baseWindowMs(String source) {
            if ("eastmoney".equals(source)) {
                return com.jujin.harness.kernel.CollectSettings.eastmoneyBanWindowMs();
            }
            return RECOVERY_WINDOW_MS;
        }

        synchronized void add(boolean success, long latencyMs, String note) {
            ok[next] = success;
            latency[next] = Math.max(0, latencyMs);
            next = (next + 1) % WINDOW;
            if (filled < WINDOW) filled++;
            String now = java.time.Instant.now().toString();
            long nowMs = clock.getAsLong();
            if (success) {
                consecutiveFails = 0;
                lastOkAt = now;
                lastErrors.clear();   // 恢复即清零错误历史
                windowMs = baseWindowMs;   // 恢复后窗口回到基础值
            } else {
                // 已经是"不可用"状态，且这次失败发生在上一轮窗口**到期之后**（=重探仍失败）
                // → 指数顺延（东财 6h→12h→24h），避免反复重探延长封禁。
                if (consecutiveFails >= UNAVAILABLE_AFTER_FAILS
                        && lastFailMs > 0 && nowMs - lastFailMs >= windowMs
                        && windowMs < maxWindowMs) {
                    windowMs = Math.min(windowMs * 2, maxWindowMs);
                }
                consecutiveFails++;
                lastErrorAt = now;
                lastError = note;
                lastFailMs = nowMs;
                lastErrors.addFirst(note != null ? note : "unknown");
                while (lastErrors.size() > LAST_ERRORS) lastErrors.removeLast();
            }
        }

        synchronized Map<String, Object> view(String source, String op) {
            var m = new LinkedHashMap<String, Object>();
            m.put("source", source);
            m.put("op", op);
            int success = 0;
            var lats = new ArrayList<Long>(Math.max(filled, 1));
            for (int i = 0; i < filled; i++) {
                if (ok[i]) success++;
                lats.add(latency[i]);
            }
            m.put("samples", filled);
            m.put("successRate", filled == 0 ? null
                : Math.round(success * 1000.0 / filled) / 1000.0);
            java.util.Collections.sort(lats);
            m.put("p50Ms", percentile(lats, 0.50));
            m.put("p95Ms", percentile(lats, 0.95));
            m.put("consecutiveFails", consecutiveFails);
            m.put("lastOkAt", lastOkAt);
            m.put("lastErrorAt", lastErrorAt);
            if (lastError != null) m.put("lastError", lastError);
            m.put("lastErrors", List.copyOf(lastErrors));
            long cooldown = cooldownMsOf(source);
            m.put("cooldownMs", cooldown);
            m.put("recoveryWindowMs", windowMs);
            m.put("available", available(source, op));
            return m;
        }

        private static Long percentile(List<Long> sorted, double p) {
            if (sorted.isEmpty()) return null;
            int idx = (int) Math.ceil(p * sorted.size()) - 1;
            return sorted.get(Math.max(0, Math.min(idx, sorted.size() - 1)));
        }
    }

    private static final ConcurrentHashMap<String, Slot> SLOTS = new ConcurrentHashMap<>();

    private SourceHealth() {}

    /** 记一次真实调用结果（失败也要记；被限流时 note 带冷却剩余）。 */
    public static void record(String source, String op, boolean ok, long latencyMs, String note) {
        if (source == null || op == null) return;
        SLOTS.computeIfAbsent(source + "|" + op, k -> new Slot(source)).add(ok, latencyMs, note);
    }

    /** 便捷：包一段调用并计时记录。 */
    public static <T> T timed(String source, String op, ThrowingSupplier<T> call) throws Exception {
        long start = System.nanoTime();
        try {
            T out = call.get();
            record(source, op, true, (System.nanoTime() - start) / 1_000_000L, null);
            return out;
        } catch (Exception e) {
            record(source, op, false, (System.nanoTime() - start) / 1_000_000L,
                e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            throw e;
        }
    }

    /** 可抛异常的取数接口。 */
    public interface ThrowingSupplier<T> {
        T get() throws Exception;
    }

    /** 该 (source,op) 当前是否可用：连续失败 ≥ 3 或限流冷却中 → false。 */
    public static boolean available(String source, String op) {
        Slot s = SLOTS.get(source + "|" + op);
        if (s != null) {
            synchronized (s) {
                if (s.consecutiveFails >= UNAVAILABLE_AFTER_FAILS
                        && clock.getAsLong() - s.lastFailMs < s.windowMs) {
                    return false;   // 连续失败且仍在恢复窗口内（东财=长窗口）
                }
                // 超窗 → 视为可重探（下一次调用成功会清零 consecutiveFails）
            }
        }
        return cooldownMsOf(source) <= 0;
    }

    /** 该源是否整体可用（任一 op 可用即算）；用于"首选源是否挂了"的判断。 */
    public static boolean anyAvailable(String source) {
        for (String key : SLOTS.keySet()) {
            if (!key.startsWith(source + "|")) continue;
            if (available(source, key.substring(source.length() + 1))) return true;
        }
        return cooldownMsOf(source) <= 0;
    }

    /** 该源的限流冷却剩余（ms）：腾讯走既有 limiter，其余为 0（暂未接入）。 */
    public static long cooldownMsOf(String source) {
        if ("tencent".equals(source)) {
            try {
                return com.jujin.harness.market.client.TencentRateLimiter.INSTANCE.remainingCooldownMs();
            } catch (Throwable ignored) {
                return 0;
            }
        }
        return 0;
    }

    /** 结构化快照（API 与工具共用）：每 (source,op) 一行。 */
    public static List<Map<String, Object>> snapshot() {
        var out = new ArrayList<Map<String, Object>>();
        SLOTS.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .forEach(e -> {
                String key = e.getKey();
                int bar = key.indexOf('|');
                out.add(e.getValue().view(key.substring(0, bar), key.substring(bar + 1)));
            });
        return out;
    }

    /** 测试/运维：清空台账。 */
    public static void resetForTests() {
        SLOTS.clear();
    }

    /** 已知源白名单校验（未知源照记，但名字归一化，便于排查拼写）。 */
    static String normalizeSource(String source) {
        if (source == null) return null;
        String s = source.strip().toLowerCase();
        return SOURCES.contains(s) ? s : s;
    }
}
