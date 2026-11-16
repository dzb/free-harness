package com.jujin.harness.agent.util;

/**
 * 文本截断单源（轮次 2 重复治理：此前 4 处逐字 {@code truncate} + 若干内联变体
 * 散落 4 个模块，省略号字符与语义各自漂移）。
 *
 * <p>两种语义刻意并存，不强行统一：
 * <ul>
 *   <li>{@link #truncate} — 原样截断（保留换行/缩进，纯长度控制）：日志、上下文块、
 *       回放预算。</li>
 *   <li>{@link #clip} — 折叠空白 + strip + 截断（紧凑单行）：喂给 LLM 的证据摘要、
 *       单行展示。</li>
 * </ul>
 */
public final class Texts {

    private Texts() {}

    /** 原样截断；超长追加省略号。null → ""。 */
    public static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    /** 折叠空白（含换行）为单行后截断；超长追加省略号。null → ""。 */
    public static String clip(String s, int max) {
        if (s == null) return "";
        String t = s.strip().replaceAll("\\s+", " ");
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
