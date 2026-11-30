package com.jujin.harness.market.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 东方财富宏观序列字段映射（显式列名，避免中文名模糊匹配）。 */
class EastmoneyMacroClientTest {

    private static String body(String row) {
        return "{\"code\":0,\"result\":{\"data\":[" + row + "]}}";
    }

    @Test
    void cpiMapsYoyAndMom() {
        var pts = EastmoneyMacroClient.parse("cpi", body(
            "{\"REPORT_DATE\":\"2026-10-01 00:00:00\",\"TIME\":\"2026年10月份\","
                + "\"NATIONAL_SAME\":0.7,\"NATIONAL_SEQUENTIAL\":0.1}"));
        assertEquals(1, pts.size());
        assertEquals("2026-10", pts.get(0).period());
        assertEquals(0.7, pts.get(0).value(), 1e-9);
        assertEquals(0.7, pts.get(0).yoy(), 1e-9);
        assertEquals(0.1, pts.get(0).mom(), 1e-9);
        assertEquals("%", pts.get(0).unit());
    }

    @Test
    void ppiAndPmiUseTheirOwnColumns() {
        var ppi = EastmoneyMacroClient.parse("ppi", body(
            "{\"REPORT_DATE\":\"2026-10-01 00:00:00\",\"BASE_SAME\":5.7}"));
        assertEquals(5.7, ppi.get(0).value(), 1e-9);

        var pmi = EastmoneyMacroClient.parse("pmi", body(
            "{\"REPORT_DATE\":\"2026-11-01 00:00:00\",\"MAKE_INDEX\":49.4,\"NMAKE_INDEX\":49.7}"));
        assertEquals(49.4, pmi.get(0).value(), 1e-9);
        var npmi = EastmoneyMacroClient.parse("pmi_nonmanufacturing", body(
            "{\"REPORT_DATE\":\"2026-11-01 00:00:00\",\"MAKE_INDEX\":49.4,\"NMAKE_INDEX\":49.7}"));
        assertEquals(49.7, npmi.get(0).value(), 1e-9);
    }

    @Test
    void gdpIsQuarterlyAndM2HasYoyMom() {
        var gdp = EastmoneyMacroClient.parse("gdp", body(
            "{\"REPORT_DATE\":\"2026-09-01 00:00:00\",\"SUM_SAME\":4.6}"));
        assertEquals("2026-Q3", gdp.get(0).period());
        assertEquals(4.6, gdp.get(0).value(), 1e-9);

        var m2 = EastmoneyMacroClient.parse("m2", body(
            "{\"REPORT_DATE\":\"2026-10-01 00:00:00\",\"BASIC_CURRENCY\":3590550.61,"
                + "\"BASIC_CURRENCY_SAME\":7.1,\"BASIC_CURRENCY_SEQUENTIAL\":-0.1595}"));
        assertEquals(3590550.61, m2.get(0).value(), 1e-6);
        assertEquals(7.1, m2.get(0).yoy(), 1e-9);
        assertEquals(-0.1595, m2.get(0).mom(), 1e-9);
        assertEquals("亿元", m2.get(0).unit());
    }
}
