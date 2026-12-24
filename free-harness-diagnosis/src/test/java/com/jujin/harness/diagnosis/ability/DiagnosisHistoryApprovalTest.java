package com.jujin.harness.diagnosis.ability;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiagnosisHistoryApprovalTest {

    @Test
    void localReflectionWriteIsAutoAllowed() {
        var a = new DiagnosisHistoryAbility(null, null);
        assertTrue(a.autoAllow("reflect_diagnosis", false));
        assertTrue(a.autoAllow("get_latest_diagnosis", true));
        assertFalse(a.autoAllow("some_other_write", false));
    }
}
