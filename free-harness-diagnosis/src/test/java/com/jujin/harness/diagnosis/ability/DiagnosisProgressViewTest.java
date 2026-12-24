package com.jujin.harness.diagnosis.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.diagnosis.DiagnosisEvent;
import com.jujin.harness.diagnosis.DiagnosisProgressRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 诊断进度查询的输出形状（通过 progressJson 纯函数）。 */
class DiagnosisProgressViewTest {

    @BeforeEach
    @AfterEach
    void reset() { DiagnosisProgressRegistry.resetForTests(); }

    @Test
    @SuppressWarnings("unchecked")
    void progressViewExposesCurrentNodeCompletedCountAndBudget() {
        var run = DiagnosisProgressRegistry.begin("CN", "300750", "momentum", "full", 1_500_000L);
        DiagnosisProgressRegistry.record(run, DiagnosisEvent.start("collect", "数据采集", 10));
        DiagnosisProgressRegistry.record(run, DiagnosisEvent.done("collect", "数据采集", 10,
            "neutral", "ok"));
        DiagnosisProgressRegistry.record(run, DiagnosisEvent.start("analyst_technical", "技术面分析", 20));

        var parsed = JsonUtils.parseObject(DiagnosisHistoryAbility.progressJson("300750", List.of(run)));
        assertEquals("300750", parsed.getString("code"));
        assertEquals(true, parsed.getBoolean("active"));
        var runs = parsed.getArray("runs");
        assertEquals(1, runs.size());
        var first = runs.getObject(0);
        assertEquals("running", first.getString("state"));
        assertEquals("full", first.getString("mode"));
        assertEquals(1L, first.getLong("completedNodes"));
        assertEquals(2L, first.getLong("nodeCount"));
        assertEquals(1_500_000L, first.getLong("timeoutMs"));
        assertEquals("analyst_technical", first.getObject("currentNode").getString("node"));
    }

    @Test
    void progressViewWithNoRunsIsExplicitlyEmpty() {
        var parsed = JsonUtils.parseObject(DiagnosisHistoryAbility.progressJson("300750", List.of()));
        assertEquals(false, parsed.getBoolean("active"));
        assertEquals(0, parsed.getArray("runs").size());
    }
}
