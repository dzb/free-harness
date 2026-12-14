package com.jujin.harness.factor.dsl;

/** DSL 产物类型（因子先行；策略预留）。 */
public enum DslKind {
    FACTOR, STRATEGY;

    public String wire() { return name().toLowerCase(java.util.Locale.ROOT); }

    public static DslKind parse(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try { return valueOf(raw.strip().toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException e) { return null; }
    }
}
