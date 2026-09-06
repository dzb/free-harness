package com.jujin.harness.data;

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
    void testDetect_HK_US() {
        assertEquals(Exchange.HKEX, Exchange.detect("00700"));
        assertEquals(Exchange.NASDAQ, Exchange.detect("AAPL"));
        assertEquals(Exchange.UNKNOWN, Exchange.detect(""));
    }
}
