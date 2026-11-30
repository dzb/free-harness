package com.jujin.harness.app.diagnosis;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** compare_diagnoses：参数校验、缺诊断进 missing、readOnly 语义。 */
class CompareStocksAbilityTest {

    private static CompareStocksAbility ability() {
        return new CompareStocksAbility(null, null, null, null);
    }

    private static String run(String json) throws Exception {
        var def = ability().tools(null).stream()
            .filter(d -> d.name().equals("compare_diagnoses")).findFirst().orElseThrow();
        return def.execute(JsonUtils.parseObject(json));
    }

    @Test
    void requiresTwoToFiveCodes() throws Exception {
        assertTrue(run("{\"codes\":[]}").contains("codes 参数缺失"));
        assertTrue(run("{\"codes\":[\"600519\"]}").contains("2–5"));
        assertTrue(run("{\"codes\":[\"600519\",\"000333\",\"601318\",\"600036\",\"000001\",\"300750\"]}")
            .contains("2–5"));
    }

    @Test
    void rejectsIllegalCode() throws Exception {
        assertTrue(run("{\"codes\":[\"600519\",\"abc\"]}").contains("非法代码"));
    }

    @Test
    void missingDiagnosisGoesToMissingAndHintsRunDiagnosis() throws Exception {
        String out = ability().report(List.of("600519", "000333"), false);
        assertTrue(out.contains("\"missing\":[\"600519\",\"000333\"]"), out);
        assertTrue(out.contains("run_diagnosis"), "要提示怎么补诊断");
        assertTrue(out.contains("\"stocks\":["), "对比表仍要返回（行情/估值部分）");
    }

    @Test
    void freshPointsToRunDiagnosisInsteadOfBlocking() {
        // ToolDef.readOnly 是静态的 → compare_diagnoses 永不写库；fresh 只给"去调 run_diagnosis"的指引
        String out = CompareStocksAbility.render(
            List.of(Map.of("code", "600519")), List.of("600519"), List.of("600519"), true);
        assertTrue(out.contains("\"running\":[\"600519\"]"));
        assertTrue(out.contains("run_diagnosis"), out);
        assertTrue(out.contains("只读"), "必须说明本工具不发起诊断");
        assertTrue(out.contains("异步"), out);
    }

    @Test
    void toolIsReadOnlyAndAlwaysApproved() {
        var ability = ability();
        assertTrue(ability.autoAllow("compare_diagnoses", true), "只读对比免审批");
    }

    @Test
    void toolDefIsMarkedReadOnly() {
        var def = ability().tools(null).stream()
            .filter(d -> d.name().equals("compare_diagnoses")).findFirst().orElseThrow();
        assertTrue(def.readOnly(), "compare_diagnoses 必须声明只读（fresh 只返回指引）");
    }

    @Test
    void renderCarriesDiagnosisFields() {
        String out = CompareStocksAbility.render(List.of(Map.of(
            "code", "600519", "name", "贵州茅台", "decision", "HOLD",
            "confidence", 0.72, "position", 35, "price", 1500, "changePct", 1.2,
            "pe", 30, "pb", 8, "diagnosedAt", "2026-11-20")), List.of(), List.of(), false);
        assertTrue(out.contains("\"decision\":\"HOLD\""));
        assertTrue(out.contains("\"confidence\":0.72"));
        assertTrue(out.contains("\"position\":35"));
        assertTrue(out.contains("\"diagnosedAt\":\"2026-11-20\""));
        assertFalse(out.contains("\"hint\""), "没有 missing 就不该有 hint");
    }
}
