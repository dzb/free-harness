package com.jujin.harness.diagnosis.ability;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * get_diagnosis_trend 的汇总口径：首次 / 维持 / 转向 / 无历史。
 * rows 与 store.query 一致：**最新在前**。
 */
class DiagnosisTrendTest {

    private static Map<String, Object> row(String ts, String decision, int conf, int pos) {
        var m = new LinkedHashMap<String, Object>();
        m.put("timestamp", ts);
        m.put("decision", decision);
        m.put("confidence", conf);
        m.put("position", pos);
        return m;
    }

    @Test
    void noHistoryYieldsNoneState() {
        var out = DiagnosisHistoryAbility.summarize("600519", List.of());
        assertEquals("none", out.get("state"));
        assertTrue(String.valueOf(out.get("hint")).contains("run_diagnosis"));
        assertEquals("基于历史诊断，不触发新诊断", out.get("note"));
    }

    @Test
    void singleEntryIsFirst() {
        var out = DiagnosisHistoryAbility.summarize("600519",
            List.of(row("2026-11-19T09:00:00Z", "BUY", 70, 10)));
        assertEquals("首次", out.get("trend"));
        assertEquals(1, out.get("count"));
        assertTrue(((List<?>) out.get("changes")).isEmpty());
        assertEquals(0, out.get("confidenceDelta"));
    }

    @Test
    void sameStanceIsHold() {
        // 最新在前：11-19 与 11-18 都是偏多（BUY / OVERWEIGHT 同口径）
        var out = DiagnosisHistoryAbility.summarize("600519", List.of(
            row("2026-11-19T09:00:00Z", "BUY", 75, 10),
            row("2026-11-18T09:00:00Z", "OVERWEIGHT", 60, 5)));
        assertEquals("维持", out.get("trend"));
        assertEquals("bullish", out.get("stance"));
        assertTrue(((List<?>) out.get("changes")).isEmpty(), "同向不应记变化");
        assertEquals(15, out.get("confidenceDelta"));
    }

    @Test
    void stanceFlipIsTurnWithChangePoint() {
        var out = DiagnosisHistoryAbility.summarize("600519", List.of(
            row("2026-11-19T09:00:00Z", "SELL", 80, 0),
            row("2026-11-18T09:00:00Z", "BUY", 65, 10),
            row("2026-11-17T09:00:00Z", "BUY", 55, 10)));
        assertEquals("转向", out.get("trend"));
        assertEquals("bearish", out.get("stance"));
        var changes = (List<?>) out.get("changes");
        assertEquals(1, changes.size(), "只有最后一条真正换向");
        @SuppressWarnings("unchecked")
        var ch = (Map<String, Object>) changes.get(0);
        assertEquals("bullish", ch.get("from"));
        assertEquals("bearish", ch.get("to"));
        assertEquals(25, out.get("confidenceDelta"), "80 - 55（最早一条）");
    }

    @Test
    void pointsAreChronologicalWithDecisionFields() {
        var out = DiagnosisHistoryAbility.summarize("600519", List.of(
            row("2026-11-19T09:00:00Z", "HOLD", 50, 0),
            row("2026-11-18T09:00:00Z", "BUY", 70, 10)));
        @SuppressWarnings("unchecked")
        var points = (List<Map<String, Object>>) out.get("points");
        assertEquals(2, points.size());
        assertEquals("BUY", points.get(0).get("decision"), "输出按时间正序（旧 → 新）");
        assertEquals("HOLD", points.get(1).get("decision"));
        assertEquals(-20, out.get("confidenceDelta"));
        assertEquals("neutral", out.get("stance"));
    }
}
