package com.jujin.agent.data.client;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.data.client.BaiduKLineClient;

class BaiduKLineClientTest {

    @Test
    void fetchesMoutaiDailyKLine() throws Exception {
        var client = new BaiduKLineClient();
        var data = client.fetchRecent("600519", 5);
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
