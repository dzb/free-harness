package com.jujin.agent.data;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;

class MootdxClientTest {

    @Test
    void fetchesKLineForMoutai() throws IOException {
        var client = new MootdxClient();
        var result = client.kline("600519", MootdxClient.Period.DAILY, 5);
        assertNotNull(result);
        assertFalse(result.isEmpty(), "Should return at least one bar");
        for (var e : result) {
            System.out.println(e.date() + " O=" + e.open() + " H=" + e.high()
                + " L=" + e.low() + " C=" + e.close() + " V=" + e.volume());
        }
        // Validate: 贵州茅台 should be > 100 CNY
        assertTrue(result.getFirst().close().doubleValue() > 100,
            "茅台 close price should be > 100, got: " + result.getFirst().close());
    }
}
