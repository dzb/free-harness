package com.jujin.harness.market.collector;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.client.SinaKLineClient;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 第二锚点重叠区校验 — 锚点一致性闸的三种裁定。 */
class AnchorValidatorTest {

    private static final LocalDate D1 = LocalDate.of(2026, 11, 12);
    private static final LocalDate D2 = LocalDate.of(2026, 11, 13);

    private static KLineBar db(LocalDate d, double o, double h, double l, double c, long v) {
        return new SinaKLineClient.SinaBar(d, BigDecimal.valueOf(o), BigDecimal.valueOf(h),
            BigDecimal.valueOf(l), BigDecimal.valueOf(c), v);
    }

    @Test
    void overlapAgreesWithinTolerance() {
        var dbBars = List.of(db(D1, 100, 102, 99, 101, 50000), db(D2, 101, 103, 100, 102, 60000));
        // 新浪口径：价格相同，volume 已换算为手（与库内一致）
        var sina = List.of(db(D1, 100.05, 102, 99, 101.09, 50000), db(D2, 101, 103, 100, 102, 60050));
        var v = AnchorValidator.validate(dbBars, sina);
        assertTrue(v.ok(), "重叠一致 → 放行");
        assertEquals(2, v.overlapDays());
    }

    @Test
    void priceMismatchBeyondToleranceRejects() {
        var dbBars = List.of(db(D1, 100, 102, 99, 101, 50000));
        // 0.5% 价差 > 0.1% 容忍（前复权口径差异特征）
        var sina = List.of(db(D1, 100.5, 102.5, 99.5, 101.5, 50000));
        var v = AnchorValidator.validate(dbBars, sina);
        assertFalse(v.ok(), "价格超容差 → 拒绝（宁缺勿污染）");
        assertTrue(v.reason().startsWith("price-mismatch"));
    }

    @Test
    void volumeDimensionMismatchRejects() {
        var dbBars = List.of(db(D1, 100, 102, 99, 101, 50000));
        // 新浪原始股数未换算（差 100 倍）
        var sina = List.of(db(D1, 100, 102, 99, 101, 5_000_000));
        var v = AnchorValidator.validate(dbBars, sina);
        assertFalse(v.ok(), "量纲不符 → 拒绝");
        assertTrue(v.reason().startsWith("volume-mismatch"));
    }

    @Test
    void noOverlapAllowsWrite() {
        // 新股/区间外：无可校验重叠 → 放行（与脚本 checked==0 语义一致）
        var dbBars = List.of(db(D1, 100, 102, 99, 101, 50000));
        var sina = List.of(db(D2.plusDays(1), 101, 103, 100, 102, 60000));
        var v = AnchorValidator.validate(dbBars, sina);
        assertTrue(v.ok());
        assertEquals(0, v.overlapDays());
    }

    @Test
    void emptySidesAllowWrite() {
        assertTrue(AnchorValidator.validate(null, List.of()).ok());
        assertTrue(AnchorValidator.validate(List.of(db(D1, 1, 1, 1, 1, 1)), List.of()).ok());
    }
}
