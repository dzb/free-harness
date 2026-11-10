package com.jujin.harness.diagnosis.dag;

import java.util.Locale;

/**
 * LLM 情绪/等级输出归一化（审计 4.1）。
 *
 * <p>模型对自由文本枚举的输出是发散的：bullish/看多/positive/slightlyBullish…
 * 旧实现原样入 ctx → 前端只认 bullish/bearish 其余画中性，中文与变体静默失真。
 * canonical() 把任何输入收敛到 bullish|neutral|bearish；grade() 收敛到 high|medium|low。
 */
public final class Sentiments {

    private Sentiments() {}

    public static final String BULLISH = "bullish";
    public static final String NEUTRAL = "neutral";
    public static final String BEARISH = "bearish";

    public static String canonical(String raw) {
        if (raw == null || raw.isBlank()) return NEUTRAL;
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.contains("bear") || s.contains("空") || s.contains("negative")
                || s.contains("回避")) return BEARISH;
        if (s.contains("bull") || s.contains("多") || s.contains("positive")
                || s.contains("买入")) return BULLISH;
        return NEUTRAL;
    }

    /** high|medium|low 收敛（含中文强/中/弱、高/中/低）；未知 → medium。 */
    public static String grade(String raw) {
        if (raw == null) return "medium";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.contains("high") || s.contains("强") || s.contains("高")) return "high";
        if (s.contains("low") || s.contains("弱") || s.contains("低")) return "low";
        return "medium";
    }
}
