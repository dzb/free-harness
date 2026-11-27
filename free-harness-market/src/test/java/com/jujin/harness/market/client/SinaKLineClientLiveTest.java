package com.jujin.harness.market.client;

import com.jujin.harness.market.KLineBar;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Tag;

/**
 * SinaKLineClient live 契约（真实接口，无 mock）：返回形状、量纲按板块换算、
 * bj 前缀可覆盖北交所。新浪对 burst 敏感——本类只打 3 个请求。
 */
@Tag("live")
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "HARNESS_LIVE", matches = "1")
class SinaKLineClientLiveTest {

    private final SinaKLineClient client = new SinaKLineClient();

    @Test
    void courtesyGate() { UpstreamCourtesy.assumeNoLiveBackend(); }

    @Test
    void mainBoardVolumeInLots() throws Exception {
        // 主板：新浪按股 → /100 换算为手（与库内一致）
        List<KLineBar> bars = client.fetchDay("000001",
            LocalDate.now().minusDays(30), LocalDate.now());
        assertFalse(bars.isEmpty(), "主板应返回数据");
        KLineBar last = bars.get(bars.size() - 1);
        assertNotNull(last.date());
        assertTrue(last.volume() > 0);
        assertEquals("NONE", last.adjust(), "第二锚点写入 NONE 口径");
    }

    @Test
    void starMarketVolumeKeptAsShares() throws Exception {
        // 科创板 688：新浪 volume 与腾讯库内同为「股」——不 /100
        List<KLineBar> bars = client.fetchDay("688449",
            LocalDate.now().minusDays(30), LocalDate.now());
        assertFalse(bars.isEmpty(), "科创板应返回数据");
        KLineBar last = bars.get(bars.size() - 1);
        assertTrue(last.volume() > 100_000, "科创板量为股级（未 /100）: " + last.volume());
    }

    @Test
    void beijingPrefixReaches920xxx() throws Exception {
        // 北交所 bj 前缀（92 开头）——脚本曾因缺此前缀全数跳过
        List<KLineBar> bars = client.fetchDay("920002",
            LocalDate.now().minusDays(30), LocalDate.now());
        assertFalse(bars.isEmpty(), "bj 前缀应返回北交所数据");
    }
}
