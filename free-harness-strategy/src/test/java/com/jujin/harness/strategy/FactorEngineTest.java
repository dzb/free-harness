package com.jujin.harness.strategy;

import com.jujin.harness.market.KLineBar;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FactorEngineTest {

    /** 最小 K 线桩（roadmap 只用 date/open/high/low/close/volume）。 */
    record Bar(LocalDate date, BigDecimal open, BigDecimal high,
               BigDecimal low, BigDecimal close, long volume) implements KLineBar {}

    /** n 根线性上涨 K 线，末 spikeBars 根放量（其余 baseVol）。 */
    private static List<KLineBar> risingBars(int n, double from, double to,
                                             long baseVol, long spikeVol, int spikeBars) {
        var bars = new ArrayList<KLineBar>();
        for (int i = 0; i < n; i++) {
            double c = from + (to - from) * i / (n - 1);
            long v = i >= n - spikeBars ? spikeVol : baseVol;
            bars.add(new Bar(LocalDate.of(2025, 1, 1).plusDays(i),
                BigDecimal.valueOf(c), BigDecimal.valueOf(c * 1.01),
                BigDecimal.valueOf(c * 0.99), BigDecimal.valueOf(c), v));
        }
        return bars;
    }

    @Test
    void latestLossUsesNewestReportDate() {
        var oldLoss = "{\"reportDate\":\"2024-09-30\",\"netProfit\":-1}";
        var latestProfit = "{\"reportDate\":\"2024-12-31\",\"netProfit\":1}";
        assertFalse(FactorEngine.latestHasLoss(List.of(oldLoss, latestProfit)));
        var latestLoss = "{\"reportDate\":\"2024-12-31\",\"netProfit\":-1}";
        var oldProfit = "{\"reportDate\":\"2024-09-30\",\"netProfit\":1}";
        assertTrue(FactorEngine.latestHasLoss(List.of(latestLoss, oldProfit)));
    }

    @Test
    void distributionTopBeatsMainRally() {
        // 极高位(position≈0.99)+巨量(volRatio≈1.8)+60日大涨 → 出货 0, 不能是主升 80
        // （主升条件是出货条件的子集，放后则出货分支永不可达）
        var bars = risingBars(100, 10, 30, 1000, 3000, 20);
        assertEquals(0, FactorEngine.roadmapStage(bars, 0.95), 1e-9);
    }

    @Test
    void mainRallyStillDetected() {
        // 高位+温和放量(volRatio≈1.46<1.5)+上涨 → 主升 80 不变
        var bars = risingBars(100, 10, 30, 1000, 1900, 20);
        assertEquals(80, FactorEngine.roadmapStage(bars, 0.90), 1e-9);
    }
}
