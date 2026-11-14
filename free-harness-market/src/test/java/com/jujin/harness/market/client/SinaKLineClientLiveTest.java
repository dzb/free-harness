package com.jujin.harness.market.client;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import java.time.LocalDate;

/** 临时 live 探针 — SinaKLineClient.fetchDay 真实行为（排查后删除或保留为 live 测试）。 */
class SinaKLineClientLiveTest {

    @Test
    void fetchDayRealProbe() throws Exception {
        var c = new SinaKLineClient();
        var bars = c.fetchDay("000635", LocalDate.of(2026, 9, 30), LocalDate.of(2026, 11, 14));
        System.out.println("[probe] bars=" + (bars == null ? "null" : bars.size()));
        if (bars != null && !bars.isEmpty()) {
            System.out.println("[probe] range: " + bars.get(0).date() + " → " + bars.get(bars.size() - 1).date());
        }
        assertNotNull(bars);
    }
}
