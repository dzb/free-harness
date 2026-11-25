package com.jujin.harness.kernel;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * 因子面板数据修订号 — 历史数据被回填/导入/财报修订时递增，
 * 让所有旧面板目录自然失效（读取侧只认当前修订号）。
 *
 * <p>文件：{@code $DATA/runtime/factor-panel.revision}，内容如 {@code r3}。
 * 日常 15:30 追加当日 K 线不递增：它只新增 {@code date > 旧面板 asOf} 的数据，
 * 不影响已生成的历史面板。
 */
public final class FactorPanelRevision {

    private static final String FILE = "factor-panel.revision";

    private FactorPanelRevision() {}

    /** 当前修订号；文件不存在/损坏 → r0。 */
    public static synchronized String current(Path runtimeDir) {
        try {
            Path f = runtimeDir.resolve(FILE);
            if (Files.isRegularFile(f)) {
                String s = Files.readString(f).strip();
                if (!s.isBlank()) return sanitize(s);
            }
        } catch (Exception ignored) {
            // 读失败按 r0；下次写入会覆盖
        }
        return "r0";
    }

    /** 递增并持久化，返回新修订号。用于深补/数据包导入/财报历史修订。 */
    public static synchronized String bump(Path runtimeDir) {
        String cur = current(runtimeDir);
        int n = 0;
        if (cur.length() > 1 && (cur.charAt(0) == 'r' || cur.charAt(0) == 'R')) {
            try { n = Integer.parseInt(cur.substring(1)); } catch (NumberFormatException ignored) { /* r0 */ }
        }
        String next = "r" + (n + 1);
        try {
            Files.createDirectories(runtimeDir);
            Path f = runtimeDir.resolve(FILE);
            Path tmp = runtimeDir.resolve("." + FILE + ".tmp-" + ProcessHandle.current().pid());
            Files.writeString(tmp, next + "\n");
            try {
                Files.move(tmp, f, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (Exception ignored) {
            // 写失败不阻断调用方（回填/导入）；运维可用 invalidate 兜底
        }
        return next;
    }

    private static String sanitize(String s) {
        String v = s.strip().replaceAll("[^A-Za-z0-9._-]", "_");
        return v.length() > 64 ? v.substring(0, 64) : v;
    }
}
