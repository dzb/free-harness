package com.jujin.agent.analyst;

/**
 * Rough token estimator for LLM context management.
 * Conservative estimates ensure we stay under model limits.
 *
 * <p>Heuristics (calibrated against DeepSeek/OpenAI tokenizers):
 * - 1 Chinese char ≈ 1.5 tokens
 * - 1 English word ≈ 1.3 tokens
 * - 1 digit/number ≈ 0.3 tokens
 * - Newline ≈ 0.2 tokens
 */
public final class TokenCounter {

    private TokenCounter() {}

    /** Estimate token count for a text. */
    public static int estimate(String text) {
        if (text == null || text.isBlank()) return 0;
        double tokens = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) tokens += 1.5;     // CJK
            else if (c >= 0x3400 && c <= 0x4DBF) tokens += 1.5; // CJK Ext-A
            else if (Character.isDigit(c)) tokens += 0.3;
            else if (c == '\n') tokens += 0.2;
            else if (Character.isWhitespace(c)) tokens += 0.1;
            else tokens += 1.0;
        }
        return (int) Math.ceil(tokens);
    }
}
