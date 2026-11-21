package com.jujin.harness.market.client;

import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.market.health.SourceHealth;
import com.jujin.harness.market.normalize.BarNormalizer;
import com.jujin.harness.market.normalize.Sources;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** TickFlow 深源：符号映射 / 截断重试与降级 / UNAUTHORIZED / 口径。 */
class TickFlowClientTest {

    private static final String OK_5 = "{\"data\":{\"timestamp\":[1794758400000,1794844800000],"
        + "\"open\":[1426.3,1458.88],\"high\":[1454.93,1461.6],"
        + "\"low\":[1425.0,1437.71],\"close\":[1453.9,1457.7],"
        + "\"volume\":[39967,35116],\"amount\":[5767305714.0,5094594655.0]}}";

    @BeforeEach
    void reset() {
        SourceHealth.resetForTests();
    }

    @Test
    void symbolMapping() {
        assertEquals("600519.SH", TickerNormalizer.toTickFlow("600519", com.jujin.harness.market.Market.CN));
        assertEquals("000001.SZ", TickerNormalizer.toTickFlow("000001", com.jujin.harness.market.Market.CN));
        assertEquals("300750.SZ", TickerNormalizer.toTickFlow("300750", com.jujin.harness.market.Market.CN));
    }

    @Test
    void parsesVolumeAsLotsAndAmountAsYuan() throws Exception {
        var client = new TickFlowClient("test-key");
        client.setRawFetcherForTests(url -> OK_5);
        var bars = client.fetchDeep("600519.SH");
        assertEquals(2, bars.size());
        assertEquals(39967L, bars.get(0).volume(), "实测 600519 是手");
        assertEquals(0, new java.math.BigDecimal("5767305714.0").compareTo(bars.get(0).amount()),
            "成交额=元（响应自带 amount 数组）");
        var spec = TickFlowClient.spec();
        assertEquals(com.jujin.harness.market.normalize.SourceSpec.VolumeUnit.LOTS, spec.volumeUnit());

        // 688 由 normalizer ×100 换成股
        var n = BarNormalizer.normalize("688981", spec,
            new ArrayList<>(bars));
        assertEquals(0, n.rejected(), n.reasons().toString());
        assertEquals(39967L * 100, n.bars().get(0).volume());
    }

    @Test
    void truncatedPayloadRetriesThenDowngradesCount() throws Exception {
        var client = new TickFlowClient("test-key");
        client.setRetryDelayForTests(0);
        var counts = new ArrayList<Integer>();
        var calls = new int[]{0};
        client.setRawFetcherForTests(url -> {
            String tail = url.substring(url.indexOf("count=") + 6);
            int c = Integer.parseInt(tail.split("&")[0]);
            assertTrue(url.contains("adjust=none"), "必须显式 raw（默认是前复权）: " + url);
            counts.add(c);
            calls[0]++;
            if (c == 2000) return "{\"data\":{\"timestamp\":[1,2,3";   // 截断
            return OK_5;
        });

        var bars = client.fetchDeep("600519.SH");
        assertEquals(2, bars.size());
        assertEquals(List.of(2000, 2000, 2000, 1500), counts,
            "2000 重试 3 次后降级 1500 成功");
    }

    @Test
    void unauthorizedIsExplicitErrorNotNoData() {
        var client = new TickFlowClient((String) null);
        client.setRetryDelayForTests(0);
        var calls = new int[]{0};
        client.setRawFetcherForTests(url -> {
            calls[0]++;
            return "{\"code\":\"UNAUTHORIZED\"}";
        });

        var e = assertThrows(TickFlowClient.TickFlowUnauthorizedException.class,
            () -> client.fetchDeep("600519.SH"));
        assertTrue(e.getMessage().contains("UNAUTHORIZED"));
        assertEquals(1, calls[0], "认证失败不重试");
        assertFalse(client.enabled());
    }

    @Test
    void persistentFailureThrowsInsteadOfReturningEmpty() {
        var client = new TickFlowClient("test-key");
        client.setRetryDelayForTests(0);
        client.setRawFetcherForTests(url -> "{\"data\":{\"timestamp\":[1");
        var e = assertThrows(java.io.IOException.class, () -> client.fetchDeep("600519.SH"));
        assertTrue(e.getMessage().contains("unavailable"), e.getMessage());
    }

    @Test
    void validEmptyPayloadIsGenuineNoData() throws Exception {
        var client = new TickFlowClient("test-key");
        client.setRawFetcherForTests(url -> "{\"data\":{\"timestamp\":[]}}");
        assertTrue(client.fetchDeep("600519.SH").isEmpty(), "结构完整但为空 = 源端无数据");
    }

    @Test
    void depthCapabilityDeclared2000() {
        assertTrue(com.jujin.harness.market.collector.KLineSourceRouter.supportsBars("tickflow", 2000));
        assertFalse(com.jujin.harness.market.collector.KLineSourceRouter.supportsBars("tickflow", 2001));
        assertTrue(com.jujin.harness.market.collector.KLineSourceRouter.supportsDeep("tickflow"));
        assertEquals(com.jujin.harness.market.normalize.SourceSpec.Depth.LIMITED_TICKFLOW_2000,
            Sources.TICKFLOW.depth());
    }
}
