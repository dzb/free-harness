package com.jujin.harness.factor.dsl;

/** DSL 生命周期状态（见 docs/dsl-lifecycle.md）。 */
public enum DslStatus {
    DRAFT, VALIDATED, PUBLISHED, DEPRECATED, DISABLED, RETIRED, DELETED, PURGED;

    public String wire() { return name().toLowerCase(java.util.Locale.ROOT); }

    public static DslStatus parse(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try { return valueOf(raw.strip().toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException e) { return null; }
    }
}
