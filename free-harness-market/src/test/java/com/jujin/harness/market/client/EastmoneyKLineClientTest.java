package com.jujin.harness.market.client;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/** 东财日线解析（固定样例，取自 2026-11-20 实测响应）+ 市场支持。 */
class EastmoneyKLineClientTest {

    /** 实测响应（600519，fqt=0 raw）。列序：日期,开,收,高,低,成交量(手),成交额(元)。 */
    private static final String SAMPLE = "{\"rc\":0,\"data\":{\"code\":\"600519\",\"market\":1,"
        + "\"name\":\"贵州茅台\",\"klines\":["
        + "\"2024-11-18,1562.00,1559.00,1575.99,1555.00,27092,4237197499.00\","
        + "\"2024-11-19,1565.00,1541.92,1569.37,1525.00,33266,5138831155.00\"]}}";

    @Test
    void parsesOhlcvWithRawUnits() {
        var bars = EastmoneyKLineClient.parse(SAMPLE);
        assertEquals(2, bars.size());
        var b = bars.get(0);
        assertEquals(LocalDate.of(2024, 11, 18), b.date());
        assertEquals(0, new BigDecimal("1562.00").compareTo(b.open()));
        assertEquals(0, new BigDecimal("1559.00").compareTo(b.close()), "第 3 列是收盘");
        assertEquals(0, new BigDecimal("1575.99").compareTo(b.high()));
        assertEquals(0, new BigDecimal("1555.00").compareTo(b.low()));
        assertEquals(27092L, b.volume(), "成交量单位=手（与库内实测一致）");
        assertEquals(0, new BigDecimal("4237197499.00").compareTo(b.amount()));
        assertEquals("NONE", b.adjust(), "raw 口径");
    }

    @Test
    void skipsBadRowsAndToleratesEmptyPayloads() {
        String withBad = "{\"data\":{\"klines\":[\"bad,row\",\"2024-11-18,1,1,1,1,1,1\"]}}";
        assertEquals(1, EastmoneyKLineClient.parse(withBad).size());
        assertTrue(EastmoneyKLineClient.parse("{\"data\":{}}").isEmpty());
        assertTrue(EastmoneyKLineClient.parse("{\"rc\":1,\"data\":null}").isEmpty());
        assertTrue(EastmoneyKLineClient.parse("not-json").isEmpty());
    }

    @Test
    void supportsShanghaiShenzhenNotBeijing() {
        assertTrue(EastmoneyKLineClient.supports("600519"));
        assertTrue(EastmoneyKLineClient.supports("000001"));
        assertTrue(EastmoneyKLineClient.supports("300750"));
        assertFalse(EastmoneyKLineClient.supports("830799"), "北交所先不支持（secid 约定未验证）");
        assertFalse(EastmoneyKLineClient.supports(null));
    }
}
