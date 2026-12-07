package com.jujin.harness.market.client;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FundamentalsClientBackupTest {

    @Test
    void backupUrlMapsOnlyPrimaryDatacenterHost() {
        String primary = "https://datacenter.eastmoney.com/api/data/v1/get?reportName=RPT_LICO_FN_CPD";
        assertEquals("https://datacenter-web.eastmoney.com/api/data/v1/get?reportName=RPT_LICO_FN_CPD",
            FundamentalsClient.backupUrl(primary));
        assertEquals("https://example.com/api", FundamentalsClient.backupUrl("https://example.com/api"));
        assertNull(FundamentalsClient.backupUrl(null));
    }
}
