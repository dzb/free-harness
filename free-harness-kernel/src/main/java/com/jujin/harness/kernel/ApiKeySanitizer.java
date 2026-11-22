package com.jujin.harness.kernel;

/**
 * API key 清洗 — 剥掉终端"括号粘贴"残留与控制字符（纯 JDK 静态原语，无依赖）。
 *
 * <p><b>为什么需要</b>（2026-11-21 实机 P0）：在终端里粘贴 key 时，终端的 bracketed paste
 * 模式会把内容包成 {@code ESC[200~<key>ESC[201~}。若尾部 ESC 丢失，config.json 里就会留下
 * {@code ESC[200~sk-…[201~} 这类值：{@code strip()} 只去空白，控制字符原样写盘，随后
 * {@code Authorization: Bearer …201~} 被上游判 401，表现为"搜索后端不可用"。
 *
 * <p>规则（按序）：删 C0/C1 控制字符（{@code <0x20}、{@code 0x7F}、{@code 0x80–0x9F}，含 ESC）
 * → 删残留标记 {@code [200~}/{@code [201~} → {@code strip()} → 若仍有空白（多行粘贴）取第一个
 * 非空 token。**幂等**：{@code sanitize(sanitize(x)).equals(sanitize(x))}。
 *
 * <p>本类只做字符串处理，不打日志、不读配置：告警由调用方按"只报长度、绝不打印内容"记录。
 */
public final class ApiKeySanitizer {

    private ApiKeySanitizer() {}

    /**
     * 清洗一个凭据值。
     *
     * @param raw 原始值（可 null）
     * @return 清洗后的值（永不为 null；可能为空串）
     */
    public static String sanitize(String raw) {
        if (raw == null) return "";
        // 1) C0（含 ESC/\n/\t）与 C1 控制字符、DEL
        String s = raw.replaceAll("[\\x00-\\x1F\\x7F\\x80-\\x9F]", "");
        // 2) bracketed paste 残留标记（ESC 已丢时剩下的形态）
        s = s.replace("[200~", "").replace("[201~", "");
        // 3) 首尾空白
        s = s.strip();
        // 4) 仍有空白（粘贴带空格/多行）→ 第一个非空 token
        if (!s.isEmpty()) {
            for (int i = 0; i < s.length(); i++) {
                if (Character.isWhitespace(s.charAt(i))) {
                    for (String token : s.split("\\s+")) {
                        if (!token.isEmpty()) return token;
                    }
                    break;
                }
            }
        }
        return s;
    }

    /** 是否发生了实际改动（调用方据此决定要不要告警）。null 与空串视为等值。 */
    public static boolean changed(String raw, String cleaned) {
        return !(raw == null ? "" : raw).equals(cleaned);
    }

    /** 只报长度的告警文案（**绝不包含 key 内容**）。 */
    public static String warning(String label, String raw, String cleaned) {
        int before = raw == null ? 0 : raw.length();
        return "检测到 " + label + " 含控制字符/终端粘贴残留，已在内存中清理（原长 "
            + before + " → 清理后 " + cleaned.length() + "）；请重新在 /setup 里保存一次以修正 config.json";
    }
}
