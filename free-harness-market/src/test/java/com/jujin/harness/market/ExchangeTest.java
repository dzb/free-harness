package com.jujin.harness.market;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Exchange 推导测试 — 覆盖 920 北交所代码段与各板块前缀。
 */
class ExchangeTest {

    @Test
    void testDetect_SSE() {
        assertEquals(Exchange.SSE, Exchange.detect("600519"));
        assertEquals(Exchange.SSE, Exchange.detect("601318"));
        assertEquals(Exchange.SSE, Exchange.detect("688306"));
        // 900 B 股（上交所）— 与 920 北交所段区分
        assertEquals(Exchange.SSE, Exchange.detect("900901"));
    }

    @Test
    void testDetect_SZSE() {
        assertEquals(Exchange.SZSE, Exchange.detect("000001"));
        assertEquals(Exchange.SZSE, Exchange.detect("002594"));
        assertEquals(Exchange.SZSE, Exchange.detect("300750"));
        assertEquals(Exchange.SZSE, Exchange.detect("301526"));
    }

    @Test
    void testDetect_BSE() {
        assertEquals(Exchange.BSE, Exchange.detect("920002"));
        assertEquals(Exchange.BSE, Exchange.detect("920019"));
        assertEquals(Exchange.BSE, Exchange.detect("832566"));
        assertEquals(Exchange.BSE, Exchange.detect("430047"));
        assertEquals(Board.BSE_BOARD, Board.detect("920002"));
    }

    @Test
    void testDetectUnknown() {
        // 多市场移除后：非法/空代码仍为 UNKNOWN，非 CN 代码不再映射到别的交易所
        assertEquals(Exchange.UNKNOWN, Exchange.detect(""));
        assertEquals(Exchange.UNKNOWN, Exchange.detect("AAPL")); // 非 A 股代码不再映射
    }
}
