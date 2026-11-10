package com.jujin.harness.diagnosis;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** G3: LLM 决策档位归一 — 变体收敛、未知不静默吞。 */
class DiagnosisTierTest {
    @Test void mapsVariants() {
        assertEquals(DiagnosisResult.Decision.BUY, DiagnosisResult.Decision.fromLlm("强烈买入"));
        assertEquals(DiagnosisResult.Decision.BUY, DiagnosisResult.Decision.fromLlm("buy"));
        assertEquals(DiagnosisResult.Decision.OVERWEIGHT, DiagnosisResult.Decision.fromLlm("OVERWEIGHT"));
        assertEquals(DiagnosisResult.Decision.OVERWEIGHT, DiagnosisResult.Decision.fromLlm("增持"));
        assertEquals(DiagnosisResult.Decision.HOLD, DiagnosisResult.Decision.fromLlm("观望"));
        assertEquals(DiagnosisResult.Decision.UNDERWEIGHT, DiagnosisResult.Decision.fromLlm("减持"));
        assertEquals(DiagnosisResult.Decision.SELL, DiagnosisResult.Decision.fromLlm("清仓"));
        assertEquals(DiagnosisResult.Decision.SELL, DiagnosisResult.Decision.fromLlm("avoid"));
    }
    @Test void unknownIsNotNullSafe() {
        assertNull(DiagnosisResult.Decision.fromLlm("梭哈"));
        assertNull(DiagnosisResult.Decision.fromLlm(null));
    }
}
