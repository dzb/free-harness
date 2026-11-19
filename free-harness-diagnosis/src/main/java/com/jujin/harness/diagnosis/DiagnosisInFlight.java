package com.jujin.harness.diagnosis;

import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 诊断在途去重 — 同一 (market,code,style,mode) 同时只允许一个 run。
 *
 * <p>审计 2026-09：诊断入口无 single-flight，双击/前端重连/scheduler auto_diag 与用户
 * 请求相撞会把同一只票的整条 LLM 管线跑两遍 — 双份真实计费、双写记忆、结果互相覆盖。
 * 重复触发直接 409，不排队（用户本意多半是"看结果"而非"再算一次"）。
 */
public final class DiagnosisInFlight {

    private DiagnosisInFlight() {}

    private static final ConcurrentHashMap<String, Boolean> RUNNING = new ConcurrentHashMap<>();
    /** 每 (market,code) 的最近一次开始时间（给 agent 工具报 running + elapsedMs）。 */
    private static final ConcurrentHashMap<String, Long> STARTED = new ConcurrentHashMap<>();

    public static String key(String market, String code, String style, String mode) {
        return market + "|" + code + "|" + style + "|" + mode;
    }

    /** 领取执行权；false = 同 key 已有 run 在途。 */
    public static boolean begin(String key) {
        boolean ok = RUNNING.putIfAbsent(key, Boolean.TRUE) == null;
        if (ok) STARTED.put(codeKeyOf(key), System.currentTimeMillis());
        return ok;
    }

    /** 领取执行权（带 market/code，便于按代码观察在途状态）。 */
    public static boolean begin(String market, String code, String style, String mode) {
        String key = key(market, code, style, mode);
        boolean ok = RUNNING.putIfAbsent(key, Boolean.TRUE) == null;
        if (ok) STARTED.put(market + "|" + code, System.currentTimeMillis());
        return ok;
    }

    public static void end(String key) {
        RUNNING.remove(key);
        STARTED.remove(codeKeyOf(key));
    }

    public static void end(String market, String code, String style, String mode) {
        RUNNING.remove(key(market, code, style, mode));
        STARTED.remove(market + "|" + code);
    }

    /** 该代码是否有诊断在途（任意 style/mode）。 */
    public static boolean inFlightFor(String market, String code) {
        for (String k : RUNNING.keySet()) {
            if (k.startsWith(market + "|" + code + "|")) return true;
        }
        return false;
    }

    /** 该代码在途诊断的开始时间（毫秒）；不在途 → empty。 */
    public static OptionalLong startedAtMs(String market, String code) {
        if (!inFlightFor(market, code)) return OptionalLong.empty();
        Long v = STARTED.get(market + "|" + code);
        return v != null ? OptionalLong.of(v) : OptionalLong.empty();
    }

    /** 该代码在途诊断已耗时（毫秒）；不在途 → empty。 */
    public static OptionalLong elapsedMs(String market, String code) {
        return startedAtMs(market, code).stream()
            .map(start -> Math.max(0, System.currentTimeMillis() - start))
            .findFirst();
    }

    /** 复合键 → {@code market|code}（begin(key) 路径用）。 */
    private static String codeKeyOf(String key) {
        String[] parts = key.split("\\|");
        return parts.length >= 2 ? parts[0] + "|" + parts[1] : key;
    }

    /** 测试/运维观察。 */
    public static int inFlight() {
        return RUNNING.size();
    }
}
