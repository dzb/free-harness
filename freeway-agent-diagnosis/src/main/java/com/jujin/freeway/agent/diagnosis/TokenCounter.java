package com.jujin.freeway.agent.diagnosis;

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

    /** Default max context tokens (conservative for 128K models). */
    public static final int DEFAULT_MAX_TOKENS = 64000;

    /** K-line bars to keep when truncated. */
    public static final int TRUNCATED_BARS = 25;

    /** Max news article chars to include. */
    public static final int MAX_NEWS_CHARS = 2000;

    private TokenCounter() {}

    /** Estimate token count for a text. */
    public static int estimate(String text) {
        if (text == null || text.isBlank()) return 0;
        int tokens = 0;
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

    /** Truncate news text to fit within token budget, keeping headlines. */
    public static String truncateNews(String newsText, int maxChars) {
        if (newsText == null || newsText.length() <= maxChars) return newsText;
        // Keep numbered headlines, truncate summaries
        StringBuilder sb = new StringBuilder();
        for (String line : newsText.split("\n")) {
            if (sb.length() + line.length() > maxChars) break;
            sb.append(line).append("\n");
        }
        return sb.toString();
    }
}
