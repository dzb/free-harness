package com.jujin.agent.strategy;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertFalse;


class GateServiceTest {

    @Test
    void missingFundamentalsDoNotPassQualityGates() {
        assertFalse(GateService.valueQualityPass(List.of()));
        assertFalse(GateService.momentumQualityPass(List.of()));
        assertFalse(GateService.valueScalePass(List.of()));
    }
}
