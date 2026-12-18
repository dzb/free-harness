package com.jujin.harness.market.store;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.store.KLineStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** B6 P1-2 回归：QFQ asOf 锚定 raw(t)×f(t)÷f(asOf)，未来事件不污染历史且不返回 t>asOf。 */
class AdjustmentFactorAsOfTest {

    private static KLineStore.Bar bar(LocalDate d, double close) {
        var p = BigDecimal.valueOf(close);
        return new KLineStore.Bar(d, p, p, p, p, 1000L, BigDecimal.valueOf(close * 1000),
            KLineStore.ADJUST_NONE);
    }

    @Test
    void qfqAsOfAnchorCancelsFutureFactorAndExcludesFutureBars() {
        var t1 = LocalDate.of(2026, 1, 5);
        var t2 = LocalDate.of(2026, 1, 6);
        var t3 = LocalDate.of(2026, 1, 7);
        // 未来除权后重构因子：t1/t2 因子变为 2，t3 因子为 1（历史价会因未来事件被放大）
        var factors = List.of(
            new AdjustmentFactorStore.Factor(t1, new BigDecimal("2")),
            new AdjustmentFactorStore.Factor(t2, new BigDecimal("2")),
            new AdjustmentFactorStore.Factor(t3, BigDecimal.ONE));
        var bars = List.of(bar(t1, 10), bar(t2, 12), bar(t3, 6));

        var anchored = AdjustmentFactorStore.applyFactors(bars, factors, KLineStore.ADJUST_QFQ, t2);
        assertEquals(2, anchored.size(), "t>asOf 的 bar 不得返回");
        assertEquals(0, new BigDecimal("10.0").compareTo(anchored.get(0).close()),
            "raw(10)×f(t2)/f(t2) 应抵消未来事件影响");
        assertEquals(0, new BigDecimal("12.0").compareTo(anchored.get(1).close()));

        // 旧锚最新口径（asOf=null）会受未来因子影响（此处乘 f(t)），结果不同
        var legacy = AdjustmentFactorStore.applyFactors(bars, factors, KLineStore.ADJUST_QFQ);
        assertEquals(0, new BigDecimal("20.0").compareTo(legacy.get(0).close()));
    }
}
