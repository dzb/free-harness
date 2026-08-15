package com.jujin.agent.data.client;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.data.client.MootdxClient;

/**
 * Mootdx K-line integration test — depends on free public TDX servers.
 * Servers accept TCP connections but may return 0 records as the TDX protocol
 * evolves. This test validates the protocol stack when data IS available.
 *
 * <p>Set env {@code MOOTDX_TEST_ENABLED=true} to force execution.
 * Otherwise skipped (TDX public servers increasingly return empty K-line responses).
 */
class MootdxClientTest {

    @Test
    @EnabledIfEnvironmentVariable(named = "MOOTDX_TEST_ENABLED", matches = "true")
    void fetchesKLineForMoutai() throws IOException {
        var client = new MootdxClient();
        var result = client.kline("600519", MootdxClient.Period.DAILY, 5);
        assertNotNull(result);
        if (result.isEmpty()) {
            System.out.println("Server returned 0 bars — known issue with TDX public servers, skipping assertions");
            return;
        }
        for (var e : result) {
            System.out.println(e.date() + " O=" + e.open() + " H=" + e.high()
                + " L=" + e.low() + " C=" + e.close() + " V=" + e.volume());
        }
        assertTrue(result.getFirst().close().doubleValue() > 100,
            "茅台 close price should be > 100, got: " + result.getFirst().close());
    }
}
