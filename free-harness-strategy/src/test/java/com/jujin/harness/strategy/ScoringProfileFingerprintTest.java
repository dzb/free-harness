package com.jujin.harness.strategy;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 评分缓存身份：权重不同 → 指纹不同；未知 id 严格解析为空。 */
class ScoringProfileFingerprintTest {

    @Test
    void fingerprintTracksWeights() {
        var a = ScoringProfile.cacheFingerprint("x", Map.of(Factor.ROE, 1.0));
        var b = ScoringProfile.cacheFingerprint("x", Map.of(Factor.ROE, 0.5));
        assertNotEquals(a, b, "权重变化必须换缓存身份");
        assertEquals(16, a.length());
    }

    @Test
    void strictFindRejectsUnknownButFromIdKeepsLegacyFallback() {
        assertTrue(ScoringProfile.find("unknown-profile").isEmpty());
        assertEquals(ScoringProfile.VALUE, ScoringProfile.fromId("unknown-profile"));
        assertEquals(ScoringProfile.MOMENTUM, ScoringProfile.find("trend").orElseThrow());
    }
}
