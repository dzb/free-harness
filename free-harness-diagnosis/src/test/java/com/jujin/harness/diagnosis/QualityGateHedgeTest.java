package com.jujin.harness.diagnosis;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** G6: 模糊词密度计量（论证纪律禁的东西由可见性兜底）。 */
class QualityGateHedgeTest {

    @Test
    void countsHedgeMarkers() {
        assertEquals(0, QualityGateService.hedgeCount("跌破 12.30 元即无条件离场。若 3 日内无量能配合则减仓。"));
        assertEquals(3, QualityGateService.hedgeCount("可能反弹，或将企稳，需要关注后续变化"));
        assertEquals(2, QualityGateService.hedgeCount("不排除政策变化，或许还有变数"));
    }
}
