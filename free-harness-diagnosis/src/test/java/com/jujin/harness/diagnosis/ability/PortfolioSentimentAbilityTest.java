package com.jujin.harness.diagnosis.ability;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** get_sentiment：只统计已有诊断，未诊断的进 missingDiag。 */
class PortfolioSentimentAbilityTest {

    private static PortfolioSentimentAbility ability(List<String> watchlist,
                                                     Map<String, List<Map<String, Object>>> history) {
        // 两个 store 都是 final → 用纯逻辑构造注入假数据
        return new PortfolioSentimentAbility(id -> watchlist,
            (code, limit) -> history.getOrDefault(code, List.of()));
    }

    @Test
    void countsBullishBearishNeutralAndMissing() {
        var a = ability(List.of("600519", "000333", "601318", "600036"), Map.of(
            "600519", List.of(Map.of("decision", "BUY", "date", "2026-11-20")),
            "000333", List.of(Map.of("decision", "SELL", "date", "2026-11-19")),
            "601318", List.of(Map.of("decision", "HOLD", "date", "2026-11-18"))));

        var m = a.summarize("default");
        assertEquals(3, m.get("total"));
        assertEquals(1, m.get("bullish"));
        assertEquals(1, m.get("bearish"));
        assertEquals(1, m.get("neutral"));
        assertEquals(1, m.get("missingDiag"), "600036 没诊断过");
        assertEquals(33.3, m.get("bullishPct"));
        assertEquals("2026-11-20", m.get("asOf"));
    }

    @Test
    void overweightUnderweightAreBullishBearish() {
        var a = ability(List.of("600519", "000333"), Map.of(
            "600519", List.of(Map.of("decision", "OVERWEIGHT", "date", "2026-11-20")),
            "000333", List.of(Map.of("decision", "UNDERWEIGHT", "date", "2026-11-20"))));
        var m = a.summarize("default");
        assertEquals(1, m.get("bullish"));
        assertEquals(1, m.get("bearish"));
    }

    @Test
    void emptyWatchlistIsZeroNotError() {
        var m = ability(List.of(), Map.of()).summarize("default");
        assertEquals(0, m.get("total"));
        assertEquals(0, m.get("missingDiag"));
        assertEquals(0.0, m.get("bullishPct"));
    }

    @Test
    void reportMentionsRunDiagnosisWhenMissing() {
        var a = ability(List.of("600519"), Map.of());
        assertTrue(a.report("default").contains("run_diagnosis"), "要提示怎么补齐");
    }
}
