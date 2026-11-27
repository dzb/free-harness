package com.jujin.harness.market.client;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Tag;

@Tag("live")
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "HARNESS_LIVE", matches = "1")
class BaiduKLineClientTest {

    @org.junit.jupiter.api.BeforeEach
    void courtesyGate() { UpstreamCourtesy.assumeNoLiveBackend(); }

    @Test
    void fetchesMoutaiDailyKLine() throws Exception {
        var client = new BaiduKLineClient();
        // 百度是共享 IP 的第三方 live 源：偶发空返回/403 限流 — 容忍重取，
        // 持续不可用则 assumption skip（个人工具不该被上游抖动打成套件红）
        java.util.List<BaiduKLineClient.BaiduKLine> data = java.util.List.of();
        Exception last = null;
        for (int i = 0; i < 3; i++) {
            try {
                data = client.fetchRecent("600519", 5);
                last = null;
                if (!data.isEmpty()) break;
            } catch (Exception e) {
                last = e;
            }
            if (i < 2) Thread.sleep(3000);
        }
        org.junit.jupiter.api.Assumptions.assumeTrue(!data.isEmpty(),
            "baidu live upstream unavailable: " + (last != null ? last.getMessage() : "empty"));
        assertNotNull(data);
        assertFalse(data.isEmpty(), "Should have K-line data");
        for (var k : data) {
            System.out.println(k.date() + " O=" + k.open() + " C=" + k.close()
                + " MA5=" + k.ma5() + " MA10=" + k.ma10() + " MA20=" + k.ma20());
        }
        assertTrue(data.getFirst().close().doubleValue() > 100, "Moutai > 100");
        assertNotNull(data.getFirst().ma5(), "MA5 should be present");
    }
}
