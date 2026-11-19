package com.jujin.harness.diagnosis;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 防递归：诊断内部（PM 编排）的工具面里**不能**有 run_diagnosis，
 * 否则诊断会自己诊断自己。
 */
class PmLoopSpecTest {

    @Test
    void pmLoopCannotRunDiagnosis() {
        assertFalse(PmLoopDiagnosis.SPEC.abilityIds().contains("diagnosis-run"),
            "PM 编排工具面不得包含发起诊断的能力: " + PmLoopDiagnosis.SPEC.abilityIds());
    }
}
