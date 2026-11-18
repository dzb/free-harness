package com.jujin.harness.diagnosis.prompt;

import com.jujin.harness.diagnosis.dag.DiagnosisKeys;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * PM 决策输出契约 — 双路径单源钉住（cindy prompt-parity 思路变体）。
 *
 * <p>{@link PmOutputContract} 是 DAG（llm_pm_* 前缀）与 PM loop（裸键）两路输出
 * JSON 的唯一字段语义源。此测试保证：渲染块 ⇔ 字段表双向全等、键无重复、
 * 路径独有字段显式存在/缺席。字段增删改 PmOutputContract.FIELDS 一处 + 本测试。
 */
class PmOutputContractTest {

    private static final Pattern KEY_IN_BLOCK = Pattern.compile("\"([A-Za-z_][A-Za-z0-9_]*)\"\\s*:");

    /** 提取渲染块里按序出现的全部键（允许重复出现 → 由调用方断言无重复）。 */
    private static List<String> keysIn(String block) {
        var m = KEY_IN_BLOCK.matcher(block);
        var out = new LinkedHashSet<String>();
        while (m.find()) out.add(m.group(1));
        return List.copyOf(out);
    }

    @Test
    void dagBlockMatchesFieldTable() {
        String block = PmOutputContract.dagJsonBlock();
        var expected = PmOutputContract.FIELDS.stream().filter(PmOutputContract.Field::inDag)
            .map(PmOutputContract.Field::dagKey).toList();
        assertEquals(expected, keysIn(block), "DAG 块键集合/顺序 ⇔ FIELDS.dagKey");
        assertTrue(block.contains(PmOutputContract.DECISION_TIERS), "档位枚举必须内联");
        assertTrue(block.contains(DiagnosisKeys.LLM_PM_DISSENT_RULING), "DAG 独有：分歧裁决");
        assertFalse(block.contains("\"assumptions\"") || block.contains("\"plan\""),
            "assumptions/plan 是 PM loop 独有——DAG 路径走 plan/trader 节点");
    }

    @Test
    void loopBlockMatchesFieldTable() {
        String block = PmOutputContract.loopJsonBlock();
        var expected = PmOutputContract.FIELDS.stream().filter(PmOutputContract.Field::inLoop)
            .map(PmOutputContract.Field::loopKey).toList();
        assertEquals(expected, keysIn(block), "PM loop 块键集合/顺序 ⇔ FIELDS.loopKey");
        assertTrue(block.contains(PmOutputContract.DECISION_TIERS), "档位枚举必须内联");
        assertTrue(block.contains("\"assumptions\"") && block.contains("\"plan\""),
            "PM loop 独有：假设与执行计划（日常诊断完整性）");
        assertFalse(block.contains(DiagnosisKeys.LLM_PM_DISSENT_RULING),
            "PM loop 无中立裁判输入，不输出分歧裁决");
    }

    @Test
    void dagKeysArePinnedToKeyConstants() {
        // llm_pm_* 键名与 DiagnosisKeys 常量双向全等（DebatePromptKeyConsistencyTest 同款）
        assertEquals(List.of(
                DiagnosisKeys.LLM_PM_DECISION, DiagnosisKeys.LLM_PM_CONFIDENCE, DiagnosisKeys.LLM_PM_POSITION,
                DiagnosisKeys.LLM_PM_KEY_FACTOR, DiagnosisKeys.LLM_PM_REASONING, DiagnosisKeys.LLM_PM_DISSENT_RULING,
                DiagnosisKeys.LLM_PM_INVALIDATION, DiagnosisKeys.LLM_PM_CONFIDENCE_BASIS),
            PmOutputContract.FIELDS.stream().filter(PmOutputContract.Field::inDag)
                .map(PmOutputContract.Field::dagKey).toList(),
            "DAG 键序变更须同步 DiagnosisGraph.finalDecide 消费方");
    }

    @Test
    void loopKeysArePinnedToParseContract() {
        assertEquals(List.of(
                "decision", "confidence", "position", "keyFactor", "reasoning",
                "invalidation", "confidenceBasis", "assumptions", "plan"),
            PmOutputContract.FIELDS.stream().filter(PmOutputContract.Field::inLoop)
                .map(PmOutputContract.Field::loopKey).toList(),
            "裸键序变更须同步 PmLoopDiagnosis.parseResult 消费方");
    }

    @Test
    void placeholdersAreNonTrivial() {
        for (var f : PmOutputContract.FIELDS) {
            assertTrue(f.placeholder() != null && f.placeholder().length() >= 5,
                f.note() + " 占位说明缺失");
        }
    }
}
