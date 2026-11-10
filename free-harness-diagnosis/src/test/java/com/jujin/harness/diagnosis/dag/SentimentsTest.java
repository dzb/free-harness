package com.jujin.harness.diagnosis.dag;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** LLM 情绪/等级输出归一（审计 4.1：中文与变体此前静默失真）。 */
class SentimentsTest {

    @Test
    void canonical_convergesVariants() {
        assertEquals("bullish", Sentiments.canonical("bullish"));
        assertEquals("bullish", Sentiments.canonical("看多"));
        assertEquals("bullish", Sentiments.canonical("positive"));
        assertEquals("bullish", Sentiments.canonical("SlightlyBullish"));
        assertEquals("bearish", Sentiments.canonical("看空"));
        assertEquals("bearish", Sentiments.canonical("bearish"));
        assertEquals("neutral", Sentiments.canonical("中性"));
        assertEquals("neutral", Sentiments.canonical("震荡"));
        assertEquals("neutral", Sentiments.canonical(null));
        assertEquals("neutral", Sentiments.canonical("  "));
    }

    @Test
    void grade_convergesVariants() {
        assertEquals("high", Sentiments.grade("high"));
        assertEquals("high", Sentiments.grade("强"));
        assertEquals("low", Sentiments.grade("低"));
        assertEquals("medium", Sentiments.grade("moderate"));
        assertEquals("medium", Sentiments.grade(null));
    }
}
