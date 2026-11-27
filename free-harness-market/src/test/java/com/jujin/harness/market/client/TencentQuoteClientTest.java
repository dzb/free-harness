package com.jujin.harness.market.client;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Tag;

@Tag("live")
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "HARNESS_LIVE", matches = "1")
class TencentQuoteClientTest {

    @org.junit.jupiter.api.BeforeEach
    void courtesyGate() { UpstreamCourtesy.assumeNoLiveBackend(); }

    @Test
    void fetchesMoutaiQuote() throws Exception {
        var client = new TencentQuoteClient();
        var q = client.fetchOne(StockIdentity.of("600519", Market.CN));
        assertNotNull(q);
        assertEquals("600519", q.code());
        String cleanName = q.name().replaceAll("^[A-Z*]+", "").strip();
        assertFalse(cleanName.isBlank(), "Name should be non-empty: " + q.name());
        assertNotNull(q.curPrice());
        System.out.println(q.name() + " price=" + q.curPrice()
            + " PE=" + q.pe() + " PB=" + q.pb()
            + " marketCap=" + q.totalValue());
        assertTrue(q.curPrice().doubleValue() > 100, "Price should be > 100");
    }

    @Test
    void batchFetch() throws Exception {
        var client = new TencentQuoteClient();
        var results = client.fetch(List.of("600519", "000858", "688017"), Market.CN);
        assertEquals(3, results.size());
        assertNotNull(results.get("600519"));
        assertNotNull(results.get("000858"));
        assertNotNull(results.get("688017"));
        results.forEach((code, q) ->
            System.out.println(code + " " + q.name() + " " + q.curPrice()));
    }
}
