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

    // ── 尾日盘中快照放宽（2026-11-21 实测 000915）─────────────────

    @Test
    void mismatchedTailOnlyIsIntradaySnapshotAndAllowed() {
        // 库内尾日 D2 是盘中快照：open/high 一致，low/close 是当时一刻的值
        var dbBars = List.of(db(D1, 100, 102, 99, 101, 50000),
            db(D2, 101, 103, 100, 102, 60000));
        var sina = List.of(db(D1, 100, 102, 99, 101, 50000),
            db(D2, 101, 103, 100, 96.9, 60000));   // close 差 ~5%
        var v = AnchorValidator.validateAllowIntradayTail(dbBars, sina);
        assertTrue(v.ok(), "仅尾日不一致 → 盘中快照尾，放行（新浪收盘值修正）");
        assertEquals("ok-intraday-tail:" + D2, v.reason());
        assertEquals(2, v.overlapDays());
    }

    @Test
    void mismatchedSecondToLastStillRejects() {
        var d0 = D1.minusDays(1);
        var dbBars = List.of(db(d0, 99, 101, 98, 100, 40000),
            db(D1, 100, 102, 99, 101, 50000), db(D2, 101, 103, 100, 102, 60000));
        // 不一致在倒数第二天 D1，尾日一致 → 仍拒绝，错误串指向 D1
        var sina = List.of(db(d0, 99, 101, 98, 100, 40000),
            db(D1, 100.5, 102.5, 99.5, 101.5, 50000), db(D2, 101, 103, 100, 102, 60000));
        var v = AnchorValidator.validateAllowIntradayTail(dbBars, sina);
        assertFalse(v.ok(), "早于尾日的不一致 = 真锚点不一致");
        assertEquals("price-mismatch:" + D1, v.reason());
    }

    @Test
    void tailVolumeOnlyMismatchIsAllowed() {
        // 尾日价一致、量差 50%（盘中快照的量是当时累计）→ 放宽同样对量生效
        var dbBars = List.of(db(D1, 100, 102, 99, 101, 50000),
            db(D2, 101, 103, 100, 102, 60000));
        var sina = List.of(db(D1, 100, 102, 99, 101, 50000),
            db(D2, 101, 103, 100, 102, 90000));
        var v = AnchorValidator.validateAllowIntradayTail(dbBars, sina);
        assertTrue(v.ok());
        assertEquals("ok-intraday-tail:" + D2, v.reason());
    }

    @Test
    void tailRelaxationIsOptInOnly() {
        // 回填窗口的尾日是历史中间某天：严格校验不得放宽（否则窗口边界不一致会被吞掉）
        var dbBars = List.of(db(D1, 100, 102, 99, 101, 50000),
            db(D2, 101, 103, 100, 102, 60000));
        var sina = List.of(db(D1, 100, 102, 99, 101, 50000),
            db(D2, 101, 103, 100, 96.9, 60000));
        var strict = AnchorValidator.validate(dbBars, sina);
        assertFalse(strict.ok(), "严格口径（回填）仍拒绝尾日不一致");
        assertEquals("price-mismatch:" + D2, strict.reason());
    }

    @Test
    void eastmoneyRawBarsAgreeWithDbButQfqBarsDoNot() {
        var dbBars = List.of(db(D1, 100, 102, 99, 101, 50000));
        // 东财 fqt=0（raw）：与库内 NONE 同口径 → 放行
        List<KLineBar> raw = List.of(new com.jujin.harness.market.client.EastmoneyKLineClient.EmBar(
            D1, new BigDecimal("100"), new BigDecimal("102"), new BigDecimal("99"),
            new BigDecimal("101"), 50000, new BigDecimal("5000000")));
        assertTrue(AnchorValidator.validate(dbBars, raw).ok(), "raw 口径必须放行");

        // 东财 fqt=1（前复权）：与 raw 库差一个分红缩放 → 必须拒绝
        // （这就是客户端固定 fqt=0 的原因；600519 2024-11-18 实测 raw 1559 vs qfq 1455.54）
        List<KLineBar> qfq = List.of(new com.jujin.harness.market.client.EastmoneyKLineClient.EmBar(
            D1, new BigDecimal("93.4"), new BigDecimal("95.3"), new BigDecimal("92.5"),
            new BigDecimal("94.3"), 50000, new BigDecimal("4700000")));
        var v = AnchorValidator.validate(dbBars, qfq);
        assertFalse(v.ok(), "QFQ 条目的价格与 raw 库不一致 → source_rejected");
        assertTrue(v.reason().startsWith("price-mismatch"), v.reason());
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
