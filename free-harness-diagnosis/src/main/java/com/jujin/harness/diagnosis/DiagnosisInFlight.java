package com.jujin.harness.diagnosis;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 诊断在途去重 — 同一 (market,code,style,mode) 同时只允许一个 run。
 *
 * <p>审计 2026-09：诊断入口无 single-flight，双击/前端重连/scheduler auto_diag 与用户
 * 请求相撞会把同一只票的整条 LLM 管线跑两遍 — 双份真实计费、双写记忆、结果互相覆盖。
 * 重复触发直接 409，不排队（用户本意多半是"看结果"而非"再算一次"）。
 *
 * <p>守卫的 key 含 mode/style：同码不同深度可并行（例如 full 卡住时跑 light）。
 * 跨模式的“是否在途”只用于展示/查询，不作为启动前的拒绝条件——
 * 是否允许并行以 {@link #begin} 的完整 key 为准。
 */
public final class DiagnosisInFlight {

    private DiagnosisInFlight() {}

    private static final ConcurrentHashMap<String, Boolean> RUNNING = new ConcurrentHashMap<>();
    /** 每个完整 key 的开始时间（ms）。同码多模式并行时各记各的，不互相覆盖。 */
    private static final ConcurrentHashMap<String, Long> STARTED = new ConcurrentHashMap<>();

    /** 一个在途诊断的展示信息（从完整 key 解析）。 */
    public record Active(String key, String market, String code, String style, String mode,
                         long startedAtMs) {}

    public static String key(String market, String code, String style, String mode) {
        return market + "|" + code + "|" + style + "|" + mode;
    }

    /** 领取执行权；false = 同 key 已有 run 在途。 */
    public static boolean begin(String key) {
        boolean ok = RUNNING.putIfAbsent(key, Boolean.TRUE) == null;
        if (ok) STARTED.put(key, System.currentTimeMillis());
        return ok;
    }

    /** 领取执行权（带 market/code，便于按代码观察在途状态）。 */
    public static boolean begin(String market, String code, String style, String mode) {
        return begin(key(market, code, style, mode));
    }

    public static void end(String key) {
        RUNNING.remove(key);
        STARTED.remove(key);
    }

    public static void end(String market, String code, String style, String mode) {
        end(key(market, code, style, mode));
    }

    /** 该代码是否有任意 style/mode 的诊断在途。 */
    public static boolean inFlightFor(String market, String code) {
        for (String k : RUNNING.keySet()) {
            if (k.startsWith(market + "|" + code + "|")) return true;
        }
        return false;
    }

    /** 该代码所有在途诊断（按开始时间升序；同码不同 mode 各自一条）。 */
    public static List<Active> activeFor(String market, String code) {
        String prefix = market + "|" + code + "|";
        var out = new ArrayList<Active>();
        for (String k : RUNNING.keySet()) {
            if (!k.startsWith(prefix)) continue;
            String[] parts = k.split("\\|", -1);
            String style = parts.length > 2 ? parts[2] : "";
            String mode = parts.length > 3 ? parts[3] : "";
            Long started = STARTED.get(k);
            out.add(new Active(k, market, code, style, mode,
                started != null ? started : 0L));
        }
        out.sort(Comparator.comparingLong(Active::startedAtMs));
        return out;
    }

    /** 该代码在途诊断的开始时间（多 mode 并行时取最早的一条，仅为兼容旧调用方）。 */
    public static OptionalLong startedAtMs(String market, String code) {
        return activeFor(market, code).stream().mapToLong(Active::startedAtMs)
            .min().stream().findFirst();
    }

    /** 该代码在途诊断已耗时（毫秒）；不在途 → empty。 */
    public static OptionalLong elapsedMs(String market, String code) {
        return startedAtMs(market, code).stream()
            .map(start -> Math.max(0, System.currentTimeMillis() - start))
            .findFirst();
    }

    /** 测试/运维观察（在途 run 数；同码不同 mode 各算一条）。 */
    public static int inFlight() {
        return RUNNING.size();
    }
}
