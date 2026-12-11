package com.jujin.harness.app.chat.program;

/** 后台程序轮来源。 */
public enum ProgramSource {
    LOOP,
    GOAL,
    SUBAGENT;

    public String wire() { return name().toLowerCase(java.util.Locale.ROOT); }

    /** 解析（大小写不敏感）；未知返回 null（读侧丢弃该条）。 */
    public static ProgramSource parse(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return valueOf(raw.strip().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
