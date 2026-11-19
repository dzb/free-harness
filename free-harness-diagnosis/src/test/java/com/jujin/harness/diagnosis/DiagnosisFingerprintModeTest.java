package com.jujin.harness.diagnosis;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;


/** 诊断指纹必须区分 light/full（审计 2026-09：旧实现同 code+style 跨 mode 互相命中）。 */
class DiagnosisFingerprintModeTest {

    @Test
    void logicHash_distinguishesMode() {
        var f = new DiagnosisFingerprint(null, null, null, null, null, null, null);
        var style = InvestStyleProfile.of("value");
        String light = f.logicHash(style, "light", "dag-json", 2, 2);
        String full = f.logicHash(style, "full", "dag-json", 2, 2);
        assertNotNull(light);
        assertNotEquals(light, full, "light/full 必须产出不同逻辑哈希");
        assertEquals(full, f.logicHash(style, "full", "dag-json", 2, 2), "同输入应稳定");
        assertNull(f.logicHash(style, "full", null, 2, 2), "dag 缺失时拒绝计算");
    }
}
