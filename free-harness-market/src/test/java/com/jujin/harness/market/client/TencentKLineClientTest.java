package com.jujin.harness.market.client;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Tag;

/**
 * 腾讯前复权 K 线客户端实时测试（live API，无 mock）。
 */
@Tag("live")
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "HARNESS_LIVE", matches = "1")
class TencentKLineClientTest {

    @org.junit.jupiter.api.BeforeEach
    void courtesyGate() { UpstreamCourtesy.assumeNoLiveBackend(); }

    /** 上游真封时 live 用例跳过(与 Baidu 同模式) — 共享 IP, 冷却期不该打红套件。 */
    private static void assumeUpstreamUsable(java.util.List<?> data) {
        org.junit.jupiter.api.Assumptions.assumeTrue(
            data != null && !data.isEmpty(), "tencent live upstream throttling/empty — skip");
    }

    private final TencentKLineClient client = new TencentKLineClient();

    @Test
    void testFetchQfq_fullWindow() {
        var bars = client.fetchQfq("600519", LocalDate.of(2019, 12, 1), LocalDate.now());
        assumeUpstreamUsable(bars);
        assertFalse(bars.isEmpty(), "600519 qfq 应有数据");
        // 覆盖 2022 年以来
        assertTrue(bars.size() > 300, "应有足够 K 线: " + bars.size());
        // 升序且价格为正（qfq 窗口内无负价）
        for (int i = 1; i < bars.size(); i++) {
            assertFalse(bars.get(i).date().isBefore(bars.get(i - 1).date()), "应升序");
        }
        assertTrue(bars.get(0).close().signum() > 0, "窗口内价格应为正");
    }

    @Test
    void testFetchQfq_latestMatchesRealPrice() {
        var bars = client.fetchQfq("000001", LocalDate.of(2026, 6, 1), LocalDate.now());
        assumeUpstreamUsable(bars);
        assertFalse(bars.isEmpty());
        // qfq 以最新价为锚：最近一根应接近实际价（>5 元量级，非失真值）
        var last = bars.get(bars.size() - 1).close().doubleValue();
        assertTrue(last > 5 && last < 500, "平安银行最新价应在合理区间: " + last);
    }

    @Test
    void testFetchDay_rawDiffersFromQfq() {
        // Only compare completed sessions. During trading hours the raw and
        // qfq requests are two snapshots seconds apart, so the latest close can
        // legitimately move by a tick between them (the production client is
        // fine; comparing two live latest prices was the flaky assertion).
        var to = LocalDate.now(ZoneId.of("Asia/Shanghai")).minusDays(1);
        var raw = client.fetchDay("600183", LocalDate.of(2024, 1, 1), to);
        assumeUpstreamUsable(raw);
        assertFalse(raw.isEmpty(), "600183 raw 日线应有数据");
        var qfq = client.fetchQfq("600183", LocalDate.of(2024, 1, 1), to);
        assumeUpstreamUsable(qfq);
        assertFalse(qfq.isEmpty(), "600183 qfq 应有数据");
        // 同一日期：raw ≠ qfq（历史分红使 qfq 压缩），区间最后一日相同（qfq 锚点）
        assertEquals(raw.get(raw.size() - 1).date(), qfq.get(qfq.size() - 1).date());
        assertEquals(0, raw.get(raw.size() - 1).close().compareTo(qfq.get(qfq.size() - 1).close()),
            "最新日 raw 与 qfq 应相等（锚点）");
        assertTrue(raw.get(0).close().compareTo(qfq.get(0).close()) > 0,
            "历史日 raw 应高于 qfq（分红压缩）: raw=" + raw.get(0).close() + " qfq=" + qfq.get(0).close());
        // 量不因复权改变
        assertEquals(raw.get(0).volume(), qfq.get(0).volume());
    }

    @Test
    void testFetchQfq_newStock() {
        // 688306 均普智能 2022-03 上市 — 起点早于上市日也应返回上市后数据
        var bars = client.fetchQfq("688306", LocalDate.of(2019, 12, 1), LocalDate.now());
        assumeUpstreamUsable(bars);
        assertFalse(bars.isEmpty());
        assertTrue(bars.get(0).date().isAfter(LocalDate.of(2022, 1, 1)),
            "新股应从上市日起有数据: " + bars.get(0).date());
    }

    @Test
    void testMarketPrefix() {
        assertEquals("sh", TencentKLineClient.marketPrefix("600519"));
        assertEquals("sh", TencentKLineClient.marketPrefix("900901"));
        assertEquals("sz", TencentKLineClient.marketPrefix("000001"));
        assertEquals("sz", TencentKLineClient.marketPrefix("300750"));
        assertEquals("bj", TencentKLineClient.marketPrefix("920002"));
        assertEquals("bj", TencentKLineClient.marketPrefix("832566"));
    }
}
