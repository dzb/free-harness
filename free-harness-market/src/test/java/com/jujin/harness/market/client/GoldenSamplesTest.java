package com.jujin.harness.market.client;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.normalize.BarNormalizer;
import com.jujin.harness.market.normalize.Sources;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 各源头 golden sample → canonical 输出（价/量/额/日期）+ 口径声明。
 * 样例取自 2026-11-20 实测响应。
 */
class GoldenSamplesTest {

    // ── 腾讯：day 行 [date, open, close, high, low, volume] ──
    private static final String TENCENT_SAMPLE = "{\"code\":0,\"data\":{\"sh600519\":{\"day\":["
        + "[\"2024-11-18\",\"1562.00\",\"1559.00\",\"1575.99\",\"1555.00\",\"27092.00\"]]}}}";

    @Test
    void tencentGolden() {
        var bars = TencentKLineClient.parsePage(TENCENT_SAMPLE, "600519", "day");
        assertNotNull(bars);
        assertEquals(1, bars.size());
        KLineBar b = bars.get(0);
        assertEquals(LocalDate.of(2024, 11, 18), b.date());
        assertEquals(0, new BigDecimal("1562.00").compareTo(b.open()));
        assertEquals(0, new BigDecimal("1559.00").compareTo(b.close()), "第 3 列是收盘");
        assertEquals(0, new BigDecimal("1575.99").compareTo(b.high()));
        assertEquals(0, new BigDecimal("1555.00").compareTo(b.low()));
        assertEquals(27092L, b.volume(), "腾讯非 688 = 手");

        // 出口即 canonical：normalizer 不再换算
        var n = BarNormalizer.normalize("600519", TencentKLineClient.spec(),
            new java.util.ArrayList<KLineBar>(bars));
        assertEquals(0, n.rejected());
        assertEquals(27092L, n.bars().get(0).volume());
        assertEquals(com.jujin.harness.market.normalize.SourceSpec.VolumeUnit.CANONICAL,
            TencentKLineClient.spec().volumeUnit());
    }

    // ── 新浪：JSON 数组，volume 为股；client 出口转手（688 不换算） ──
    private static final String SINA_SAMPLE = "[{\"day\":\"2024-11-18 00:00:00\","
        + "\"open\":\"1562.000\",\"high\":\"1575.990\",\"low\":\"1555.000\","
        + "\"close\":\"1559.000\",\"volume\":\"2709200\"}]";

    @Test
    void sinaGoldenConvertsSharesToLots() {
        var client = new SinaKLineClient();
        var bars = client.parse("600519", SINA_SAMPLE,
            LocalDate.of(2024, 11, 1), LocalDate.of(2024, 11, 30));
        assertEquals(1, bars.size());
        assertEquals(27092L, bars.get(0).volume(), "股 → 手（/100）");
        assertEquals(0, new BigDecimal("1559.000").compareTo(bars.get(0).close()));
    }

    @Test
    void sinaGoldenKeeps688Shares() {
        var client = new SinaKLineClient();
        String sample = SINA_SAMPLE.replace("\"2709200\"", "\"82897403\"");
        var bars = client.parse("688981", sample,
            LocalDate.of(2024, 11, 1), LocalDate.of(2024, 11, 30));
        assertEquals(82897403L, bars.get(0).volume(), "688 新浪与库内同为股，不换算");
    }

    // ── 东财：手（全板块）+ 元 ──
    private static final String EM_SAMPLE = "{\"rc\":0,\"data\":{\"code\":\"688981\",\"klines\":["
        + "\"2024-11-18,95.70,92.30,97.50,91.37,828974,7818657520.00\"]}}";

    @Test
    void eastmoneyGoldenIsLotsAndNeedsConversionFor688() {
        var bars = EastmoneyKLineClient.parse(EM_SAMPLE);
        assertEquals(1, bars.size());
        assertEquals(828974L, bars.get(0).volume(), "东财 688 也是手");
        var spec = EastmoneyKLineClient.spec();
        assertEquals(com.jujin.harness.market.normalize.SourceSpec.VolumeUnit.LOTS,
            spec.volumeUnit());

        var n = BarNormalizer.normalize("688981", spec, bars);
        assertEquals(0, n.rejected(), n.reasons().toString());
        assertEquals(82_897_400L, n.bars().get(0).volume(), "canonical 688 = 股（×100）");
        assertEquals(0, new BigDecimal("7818657520.00").compareTo(n.bars().get(0).amount()));
    }

    // ── 百度：[epoch, time, open, close, volume, high?, low?, amount, ...] ──
    @Test
    void baiduGoldenParsesButSpecIsUnknown() {
        // cols: 0 epoch, 2 open, 3 close, 4 volume, 5 low, 6 high, 7 amount
        String sample = "{\"Result\":{\"newMarketData\":{\"marketData\":"
            + "\"1731859200,2024-11-18,1562.00,1559.00,27092,1555.00,1575.99,4237197499.00\"}}}";
        var bars = new BaiduKLineClient().parse(sample);
        assertEquals(1, bars.size());
        assertEquals(LocalDate.of(2024, 11, 18), bars.get(0).date());
        assertEquals(27092L, bars.get(0).volume());
        assertEquals(com.jujin.harness.market.normalize.SourceSpec.VolumeUnit.UNKNOWN,
            BaiduKLineClient.spec().volumeUnit(), "百度口径未核实 → UNKNOWN");
        assertEquals(1, BarNormalizer.normalize("600519", BaiduKLineClient.spec(),
            new java.util.ArrayList<KLineBar>(bars)).rejected());
    }

    @Test
    void hithinkSpecIsUnknownSoBarsAreRejected() {
        assertEquals(com.jujin.harness.market.normalize.SourceSpec.VolumeUnit.UNKNOWN,
            HiThinkClient.spec().volumeUnit());
        KLineBar sample = new BarNormalizer.CanonicalBar(LocalDate.of(2024, 11, 18),
            new BigDecimal("10"), new BigDecimal("12"), new BigDecimal("9"),
            new BigDecimal("10"), 100, BigDecimal.ZERO);
        assertEquals(1, BarNormalizer.normalize("600519", HiThinkClient.spec(),
            List.of(sample)).rejected());
    }

    @Test
    void allSpecsDeclareDepthAsReviewed() {
        assertEquals(com.jujin.harness.market.normalize.SourceSpec.Depth.FULL,
            Sources.TENCENT.depth());
        assertEquals(com.jujin.harness.market.normalize.SourceSpec.Depth.FULL,
            Sources.EASTMONEY.depth());
        assertEquals(com.jujin.harness.market.normalize.SourceSpec.Depth.LIMITED_500,
            Sources.SINA.depth());
        assertEquals(com.jujin.harness.market.normalize.SourceSpec.Depth.LIMITED_420,
            Sources.HITHINK.depth());
    }
}
