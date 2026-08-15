package com.jujin.agent.data.client;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import com.jujin.agent.data.client.TencentKLineClient;

/**
 * 腾讯前复权 K 线客户端实时测试（live API，无 mock）。
 */
class TencentKLineClientTest {

    private final TencentKLineClient client = new TencentKLineClient();

    @Test
    void testFetchQfq_fullWindow() {
        var bars = client.fetchQfq("600519", LocalDate.of(2019, 12, 1), LocalDate.now());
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
        assertFalse(bars.isEmpty());
        // qfq 以最新价为锚：最近一根应接近实际价（>5 元量级，非失真值）
        var last = bars.get(bars.size() - 1).close().doubleValue();
        assertTrue(last > 5 && last < 500, "平安银行最新价应在合理区间: " + last);
    }

    @Test
    void testFetchQfq_newStock() {
        // 688306 均普智能 2022-03 上市 — 起点早于上市日也应返回上市后数据
        var bars = client.fetchQfq("688306", LocalDate.of(2019, 12, 1), LocalDate.now());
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
