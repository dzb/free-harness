package com.jujin.harness.strategy;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertFalse;


class GateRulesTest {

    @Test
    void missingFundamentalsDoNotPassQualityGates() {
        assertFalse(GateRules.valueQualityPass(List.of()));
        assertFalse(GateRules.momentumQualityPass(List.of()));
    }
}
