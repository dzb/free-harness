package com.jujin.harness.market.client;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/** 东财研报响应解析契约（字段别名/JSONP 包裹/PDF 链接）。 */
class EastmoneyResearchReportClientTest {

    @Test
    void parsesJsonpWrappedRows() {
        String raw = "var data = {\"data\":[{\"infoCode\":\"ABC123\","
            + "\"stockCode\":\"600519\",\"title\":\"白酒龙头提价\",\"orgSName\":\"中信证券\","
            + "\"researcher\":\"张三\",\"emRatingName\":\"买入\",\"publishDate\":\"2026-08-20 00:00:00\","
            + "\"industryName\":\"白酒\",\"predictThisYearEps\":\"12.3\","
            + "\"predictThisYearPe\":\"20.5\",\"predictNextYearEps\":\"14.0\"}],"
            + "\"TotalPage\":1};";
        var rows = EastmoneyResearchReportClient.parse("600519", raw);
        assertEquals(1, rows.size());
        var r = rows.get(0);
        assertEquals("ABC123", r.infoCode());
        assertEquals("600519", r.code());
        assertEquals("白酒龙头提价", r.title());
        assertEquals("中信证券", r.org());
        assertEquals("张三", r.analysts());
        assertEquals("买入", r.rating());
        assertEquals(LocalDate.of(2026, 8, 20), r.publishDate());
        assertEquals(12.3, r.epsThisYear(), 1e-9);
        assertEquals("https://pdf.dfcfw.com/pdf/H3_ABC123_1.pdf", r.pdfUrl());
        assertEquals("eastmoney-report", r.source());
    }

    @Test
    void badOrEmptyPayloadYieldsEmptyList() {
        assertTrue(EastmoneyResearchReportClient.parse("600519", "").isEmpty());
        assertTrue(EastmoneyResearchReportClient.parse("600519", "not json").isEmpty());
        assertTrue(EastmoneyResearchReportClient.parse("600519", "{\"data\":[]}").isEmpty());
    }
}
