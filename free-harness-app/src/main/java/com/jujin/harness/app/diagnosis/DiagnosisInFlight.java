package com.jujin.harness.app.diagnosis;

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

    public static String key(String market, String code, String style, String mode) {
        return market + "|" + code + "|" + style + "|" + mode;
    }

    /** 领取执行权；false = 同 key 已有 run 在途。 */
    public static boolean begin(String key) {
        return RUNNING.putIfAbsent(key, Boolean.TRUE) == null;
    }

    public static void end(String key) {
        RUNNING.remove(key);
    }

    /** 测试/运维观察。 */
    public static int inFlight() {
        return RUNNING.size();
    }
}
