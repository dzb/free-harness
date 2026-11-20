package com.jujin.harness.market.normalize;

import com.jujin.harness.market.KLineBar;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 入市闸门：6 类拒绝 + 688 量纲换算 + canonical 常量与实测一致。
 *
 * <p>实测依据（2026-11-20 真库只读）：600519 2024-11-18 volume=27092、amount≈27092×100×1559
 * （手/元）；688981 同日 volume=82,897,403、amount≈82,897,403×92.30（股/元）。
 */
class BarNormalizerTest {

    private static KLineBar bar(LocalDate d, double o, double h, double l, double c,
                                long v, double amount) {
        return new BarNormalizer.CanonicalBar(d, bd(o), bd(h), bd(l), bd(c), v, bd(amount));
    }

    private static BigDecimal bd(double v) { return BigDecimal.valueOf(v); }

    private static BarNormalizer.Normalized normalize(String code, SourceSpec spec, KLineBar... bars) {
        return BarNormalizer.normalize(code, spec, List.of(bars));
    }

    @Test
    void canonicalConstantsMatchMeasuredLibrary() {
        assertEquals(SourceSpec.Adjust.NONE, Canonical.ADJUST);
        assertEquals(SourceSpec.AmountUnit.YUAN, Canonical.AMOUNT_UNIT);
        assertEquals(2, Canonical.PRICE_SCALE);
        assertEquals(SourceSpec.VolumeUnit.LOTS, Canonical.volumeUnitFor("600519"));
        assertEquals(SourceSpec.VolumeUnit.LOTS, Canonical.volumeUnitFor("300750"));
        assertEquals(SourceSpec.VolumeUnit.SHARES, Canonical.volumeUnitFor("688981"),
            "688 = 股（已知欠账，历史既定）");
        assertEquals(82897403L, Canonical.toShares("688981", 82897403L));
        assertEquals(2709200L, Canonical.toShares("600519", 27092L));
    }

    @Test
    void rejectsSixStructuralClasses() {
        var d = LocalDate.of(2024, 11, 18);
        var spec = Sources.TENCENT;
        // 1) 价 <= 0
        assertEquals(1, normalize("600519", spec, bar(d, 0, 1, 0, 0, 100, 0)).rejected());
        // 2) high < max(open, close)
        assertEquals(1, normalize("600519", spec, bar(d, 10, 9, 8, 10, 100, 0)).rejected());
        // 3) low > min(open, close)
        assertEquals(1, normalize("600519", spec, bar(d, 10, 12, 11, 10, 100, 0)).rejected());
        // 4) volume < 0
        assertEquals(1, normalize("600519", spec, bar(d, 10, 12, 9, 11, -5, 0)).rejected());
        // 5) amount 与 volume×close 对不上（量错 100 倍 → 量纲错位）
        //    正常：100 手 = 10000 股 × 10 元 = 100000 元；这里 amount 只给 1000
        assertEquals(1, normalize("600519", spec, bar(d, 10, 12, 9, 10, 100, 1_000)).rejected());
        // 6) 同批重复日期
        var dup = normalize("600519", spec,
            bar(d, 10, 12, 9, 10, 100, 100_000), bar(d, 10, 12, 9, 10, 200, 200_000));
        assertEquals(1, dup.rejected(), "重复日期保留首根");
        assertEquals(1, dup.bars().size());
        assertTrue(dup.reasons().get(0).startsWith("duplicate-date"), dup.reasons().get(0));
    }

    @Test
    void amountZeroIsTreatedAsMissingNotRejected() {
        var d = LocalDate.of(2024, 11, 18);
        // 近期行 amount=0（源未提供成交额）——只校验价与量
        var n = normalize("600519", Sources.TENCENT, bar(d, 10, 12, 9, 10, 100, 0));
        assertEquals(0, n.rejected());
        assertEquals(1, n.bars().size());
    }

    @Test
    void eastmoneyLotsConvertedFor688Only() {
        var d = LocalDate.of(2024, 11, 18);
        // 688981：东财 828,974 手 → canonical 82,897,400 股；amount≈股×价
        double close = 92.30;
        long lots = 828_974;
        double amount = lots * 100 * close;
        var n = normalize("688981", Sources.EASTMONEY,
            bar(d, 95.70, 97.50, 91.37, close, lots, amount));
        assertEquals(0, n.rejected(), n.reasons().toString());
        assertEquals(lots * 100, n.bars().get(0).volume(), "688 东财手 → 股 ×100");

        // 非 688 不换算
        var n2 = normalize("600519", Sources.EASTMONEY,
            bar(d, 1562, 1575.99, 1555, 1559, 27092, 27092L * 100 * 1559));
        assertEquals(27092L, n2.bars().get(0).volume());
    }

    @Test
    void sinaOutputIsAlreadyCanonical() {
        // 新浪 client 出口已换算（股→手、688 不换算）→ normalizer 不再动
        var d = LocalDate.of(2024, 11, 18);
        var n = normalize("600519", Sources.SINA, bar(d, 10, 12, 9, 10, 100, 100_000));
        assertEquals(100L, n.bars().get(0).volume());
        var n688 = normalize("688981", Sources.SINA, bar(d, 10, 12, 9, 10, 1_000, 10_000));
        assertEquals(1_000L, n688.bars().get(0).volume(), "688 新浪为股，不换算");
    }

    @Test
    void unknownSpecRejectsWholeBatch() {
        var d = LocalDate.of(2024, 11, 18);
        var n = normalize("600519", Sources.HITHINK, bar(d, 10, 12, 9, 10, 100, 0));
        assertEquals(0, n.bars().size());
        assertEquals(1, n.rejected());
        assertTrue(n.reasons().get(0).startsWith("spec-unknown"), n.reasons().get(0));

        var b = normalize("600519", Sources.BAIDU, bar(d, 10, 12, 9, 10, 100, 0));
        assertEquals(1, b.rejected(), "百度口径未核实 → 拒绝入市");
    }

    @Test
    void negativeVolume100xRegressionIsCaught() {
        // 防回归关键用例：把东财 688 的量按"已是股"直接写（少乘 100）→ amount 比值偏 100 倍
        var d = LocalDate.of(2024, 11, 18);
        double close = 92.30;
        long lots = 828_974;
        var wrong = new BarNormalizer.CanonicalBar(d, bd(95.70), bd(97.50), bd(91.37),
            bd(close), lots, bd(lots * 100 * close));   // 量按股写，额按手算
        var n = normalize("688981", Sources.TENCENT, wrong);   // TENCENT=canonical，不再乘 100
        assertEquals(1, n.rejected(), "量错 100 倍必须被 amount 容差抓住");
        assertTrue(n.reasons().get(0).startsWith("amount-ratio-out-of-range"), n.reasons().get(0));
    }
}
