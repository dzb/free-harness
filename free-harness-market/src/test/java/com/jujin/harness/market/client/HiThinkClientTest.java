package com.jujin.harness.market.client;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 同花顺金融数据服务 (hithink-finance) 真集成测试 — 线上 API，无 mock。
 *
 * <p>需要 API Key：环境变量 {@code HITHINK_FINANCE_API_KEY} 或
 * {@code ~/.free-harness/config.json} 的 {@code hithink.apiKey}。无 Key 时跳过（不失败）。
 * 全局限流 2s/请求 — 本类共 ~6 个请求，约 12s，属预期内。
 */
class HiThinkClientTest {

    @org.junit.jupiter.api.BeforeEach
    void courtesyGate() { UpstreamCourtesy.assumeNoLiveBackend(); }

    /** 测试 Key 解析：env/sysprop → ~/.free-harness/config.json → null。 */
    private static String resolveTestKey() {
        String k = HiThinkClient.resolveKey("");
        if (k != null) return k;
        try {
            var cfg = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                java.nio.file.Files.readString(java.nio.file.Path.of(
                    System.getProperty("user.home"), ".free-harness", "config.json")));
            var hithink = cfg != null ? cfg.getObject("hithink") : null;
            k = hithink != null ? hithink.getString("apiKey") : null;
            return k != null && !k.isBlank() ? k.trim() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static HiThinkClient client() {
        return new HiThinkClient(com.jujin.harness.market.http.AgentHttpClient.defaultInstance(),
            resolveTestKey());
    }

    private static boolean keyPresent() {
        return resolveTestKey() != null;
    }

    @Test
    void valuationSnapshot() throws Exception {
        if (!keyPresent()) { System.out.println("HiThinkClientTest: no API key — skipped"); return; }
        var client = client();
        assertTrue(client.enabled());
        var v = client.valuation("600519");
        assertNotNull(v);
        assertEquals("600519", v.ticker());
        System.out.println(HiThinkClient.formatValuation(v));
        assertNotNull(v.peTtm(), "PE_TTM should be present");
        assertTrue(v.peTtm() > 0);
    }

    @Test
    void dragonTigerBoard() throws Exception {
        if (!keyPresent()) { System.out.println("HiThinkClientTest: no API key — skipped"); return; }
        var client = client();
        var board = client.dragonTiger("all");
        assertNotNull(board);
        assertNotNull(board.tradeDate());
        System.out.println("dragon-tiger " + board.tradeDate() + " stocks=" + board.stocks().size());
        if (!board.stocks().isEmpty()) {
            System.out.println(HiThinkClient.formatDragonTiger(board).lines().limit(3).reduce((a, b) -> a + "\n" + b).orElse(""));
        }
    }

    @Test
    void tradingCalendar() throws Exception {
        if (!keyPresent()) { System.out.println("HiThinkClientTest: no API key — skipped"); return; }
        var client = client();
        var days = client.tradingDays();
        assertFalse(days.isEmpty());
        System.out.println("official trading days: " + days.size()
            + " (" + days.get(0) + " .. " + days.get(days.size() - 1) + ")");
        assertTrue(days.size() > 200, "近一年交易日应 >200");
        // 最近一个交易日不应早于 5 天前（长假容忍）
        LocalDate last = days.get(days.size() - 1);
        assertFalse(last.isBefore(LocalDate.now().minusDays(10)));
    }

    @Test
    void limitUpPoolNoError() throws Exception {
        if (!keyPresent()) { System.out.println("HiThinkClientTest: no API key — skipped"); return; }
        var client = client();
        var pool = client.limitUpPool(1, 5);
        // 非交易日返回空集属正常；交易日可能有数据
        System.out.println("limit-up pool entries=" + pool.size());
        if (!pool.isEmpty()) {
            System.out.println(HiThinkClient.formatLimitPool(pool).lines().limit(3).reduce((a, b) -> a + "\n" + b).orElse(""));
        }
    }

    @Test
    void anomalyByStock() throws Exception {
        if (!keyPresent()) { System.out.println("HiThinkClientTest: no API key — skipped"); return; }
        var client = client();
        var anomalies = client.anomalyByStocks(List.of("600519"));
        System.out.println("anomalies for 600519: " + anomalies.size());
        if (!anomalies.isEmpty()) {
            System.out.println(HiThinkClient.formatAnomalies(anomalies));
        }
        assertNotNull(anomalies);
    }

    @Test
    void tickerSearch() throws Exception {
        if (!keyPresent()) { System.out.println("HiThinkClientTest: no API key — skipped"); return; }
        var client = client();
        var hits = client.tickerSearch("贵州茅台", 5);
        assertFalse(hits.isEmpty());
        var first = hits.get(0);
        System.out.println(first.thscode() + " " + first.name() + " [" + first.assetType() + "]");
        assertEquals("600519.SH", first.thscode());
    }
}
