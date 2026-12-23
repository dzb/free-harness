package com.jujin.harness.diagnosis;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.OptionalLong;

/**
 * Compatibility read/begin facade for the single diagnosis run registry
 * ({@link DiagnosisProgressRegistry}). There is no second RUNNING/STARTED map:
 * active state and progress share the same Run objects, and the service acquires
 * single-flight via {@link DiagnosisProgressRegistry#tryBegin}.
 */
public final class DiagnosisInFlight {

    private DiagnosisInFlight() {}

    private static final long DEFAULT_TIMEOUT_MS = 25L * 60_000L;

    /** 一个在途诊断的展示信息（从完整 key 解析）。 */
    public record Active(String key, String market, String code, String style, String mode,
                         long startedAtMs) {}

    public static String key(String market, String code, String style, String mode) {
        return market + "|" + code + "|" + style + "|" + mode;
    }

    /** Compatibility begin(key) for old callers/tests. New service uses ProgressRegistry.tryBegin. */
    public static boolean begin(String key) {
        String[] p = parseKey(key);
        if (p == null) return false;
        return begin(p[0], p[1], p[2], p[3]);
    }

    public static boolean begin(String market, String code, String style, String mode) {
        return DiagnosisProgressRegistry.tryBegin(market, code, style, mode, DEFAULT_TIMEOUT_MS) != null;
    }

    public static void end(String key) {
        String[] p = parseKey(key);
        if (p != null) end(p[0], p[1], p[2], p[3]);
    }

    public static void end(String market, String code, String style, String mode) {
        var run = DiagnosisProgressRegistry.activeRun(market, code, style, mode);
        if (run != null) DiagnosisProgressRegistry.finish(run, "succeeded", null);
    }

    /** 该代码是否有任意 style/mode 的诊断在途。 */
    public static boolean inFlightFor(String market, String code) {
        return !activeFor(market, code).isEmpty();
    }

    public static List<Active> activeFor(String market, String code) {
        if (code == null) return List.of();
        var out = new ArrayList<Active>();
        for (var r : DiagnosisProgressRegistry.runsForCode(code)) {
            if (!r.active() || !r.market.equals(market)) continue;
            out.add(new Active(key(r.market, r.code, r.style, r.mode), r.market, r.code,
                r.style, r.mode, r.startedAtMs));
        }
        out.sort(Comparator.comparingLong(Active::startedAtMs));
        return out;
    }

    public static OptionalLong startedAtMs(String market, String code) {
        return activeFor(market, code).stream().mapToLong(Active::startedAtMs)
            .min().stream().findFirst();
    }

    public static OptionalLong elapsedMs(String market, String code) {
        return startedAtMs(market, code).stream()
            .map(start -> Math.max(0, System.currentTimeMillis() - start))
            .findFirst();
    }

    public static int inFlight() {
        return DiagnosisProgressRegistry.activeCount();
    }

    private static String[] parseKey(String key) {
        if (key == null) return null;
        String[] p = key.split("\\|", -1);
        return p.length == 4 ? p : null;
    }
}
