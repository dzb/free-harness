package com.jujin.harness.app.tui;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 启动页未就绪明细：不能只显示 15/16，要能指出具体股票与原因。 */
class TuiReadinessTest {

    @Test
    void listsOnlyNotReadyStocksWithReason() {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("watchlist", List.of(
            Map.of("code", "600000", "name", "浦发银行", "klineReady", false,
                "fundamentalsReady", true, "notReadyReason", "日线 180 根 < 250"),
            Map.of("code", "600519", "name", "贵州茅台", "klineReady", true,
                "fundamentalsReady", true),
            Map.of("code", "000001", "name", "平安银行", "klineReady", false,
                "fundamentalsReady", false, "skipped", false)));

        var issues = TuiSystemCommands.readinessIssues(status);
        assertEquals(2, issues.size());
        assertEquals("600000", issues.get(0).code());
        assertEquals("日线 180 根 < 250", issues.get(0).reason());
        assertEquals("日线未就绪；财报未就绪", issues.get(1).reason());
    }
}
