package com.jujin.freeway.agent.data;

import com.jujin.freeway.http.HttpContext;

import java.math.BigDecimal;

/** Shared helpers used across data-layer clients and modules. */
public final class DataUtils {

    private DataUtils() {}

    /** Field accessor: returns field[i] or empty string. */
    public static String nvl(String[] f, int i) {
        return i < f.length ? f[i].strip() : "";
    }

    /** Parse BigDecimal from field, null on empty. */
    public static BigDecimal bd(String[] f, int i) {
        String v = nvl(f, i);
        return v.isEmpty() ? null : new BigDecimal(v);
    }

    /** Parse BigDecimal from string, null on empty. */
    public static BigDecimal bd(String s) {
        if (s == null || s.isBlank()) return null;
        try { return new BigDecimal(s); } catch (NumberFormatException e) { return null; }
    }

    /** Parse long from field, 0 on empty. */
    public static long lng(String[] f, int i) {
        String v = nvl(f, i);
        return v.isEmpty() ? 0L : Long.parseLong(v);
    }

    /** Parse int query parameter with default. */
    public static int intParam(HttpContext ctx, String name, int def) {
        String v = ctx.queryParam(name);
        if (v == null || v.isBlank()) return def;
        try { return Integer.parseInt(v); } catch (NumberFormatException e) { return def; }
    }
}
