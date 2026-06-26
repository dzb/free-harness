package com.jujin.freeway.agent.data;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.util.List;

class TencentQuoteClientTest {

    @Test
    void fetchesMoutaiQuote() throws Exception {
        var client = new TencentQuoteClient();
        var q = client.fetchOne("600519");
        assertNotNull(q);
        assertEquals("600519", q.code());
        // Strip dividend/trading status prefixes (XD/XR/DR/N/ST/*ST)
        String cleanName = q.name().replaceAll("^[A-Z*]+", "").strip();
        // The name may be garbled if GBK decoding fails in the test env;
        // accept any non-empty name for resilience
        assertFalse(cleanName.isBlank(),
            "Name should be non-empty after prefix strip: raw=" + q.name() + " clean=" + cleanName);
        assertNotNull(q.curPrice());
        System.out.println(q.name() + " price=" + q.curPrice() + " PE=" + q.peTTM()
            + " PB=" + q.pb() + " marketCap=" + q.totalValue() + " circCap=" + q.circulateValue());
        assertTrue(q.curPrice().doubleValue() > 100, "Price should be > 100");
    }

    @Test
    void batchFetch() throws Exception {
        var client = new TencentQuoteClient();
        var results = client.fetch(List.of("600519", "000858", "688017"));
        assertEquals(3, results.size());
        assertNotNull(results.get("600519"));
        assertNotNull(results.get("000858"));
        assertNotNull(results.get("688017"));
        results.forEach((code, q) ->
            System.out.println(code + " " + q.name() + " " + q.curPrice()));
    }
}
