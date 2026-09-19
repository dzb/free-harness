package com.jujin.harness.data.client;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BaiduKLineClientTest {

    @Test
    void fetchesMoutaiDailyKLine() throws Exception {
        var client = new BaiduKLineClient();
        // 百度偶发空返回（上游限流抖动）— 容忍性重取，避免套件假红
        java.util.List<BaiduKLineClient.BaiduKLine> data = java.util.List.of();
        for (int i = 0; i < 3 && data.isEmpty(); i++) {
            if (i > 0) Thread.sleep(2000);
            data = client.fetchRecent("600519", 5);
        }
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
