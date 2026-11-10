package com.jujin.harness.diagnosis.prompt;

/**
 * Financial-number formatting shared by prompt builders and structured outputs.
 *
 * <p>Kept tiny and dependency-free so both analyst prompts and the graph can use
 * it without pulling in the data layer.
 */
public final class PromptUtils {

    private PromptUtils() {}

    /** True when the value is null, blank, or an empty JSON container/placeholder. */
    public static boolean isBlankish(String s) {
        if (s == null) return true;
        String t = s.strip();
        return t.isEmpty() || "[]".equals(t) || "{}".equals(t) || "null".equals(t);
    }

    /** Collapse whitespace and truncate, appending an ellipsis when cut. */
    public static String clip(String s, int max) {
        if (s == null) return "";
        String t = s.strip().replaceAll("\\s+", " ");
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
