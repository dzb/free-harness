package com.jujin.harness.strategy;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;


class FactorEngineTest {

    @Test
    void latestLossUsesNewestReportDate() {
        var oldLoss = "{\"reportDate\":\"2024-09-30\",\"netProfit\":-1}";
        var latestProfit = "{\"reportDate\":\"2024-12-31\",\"netProfit\":1}";
        assertFalse(FactorEngine.latestHasLoss(List.of(oldLoss, latestProfit)));
        var latestLoss = "{\"reportDate\":\"2024-12-31\",\"netProfit\":-1}";
        var oldProfit = "{\"reportDate\":\"2024-09-30\",\"netProfit\":1}";
        assertTrue(FactorEngine.latestHasLoss(List.of(latestLoss, oldProfit)));
    }
}
