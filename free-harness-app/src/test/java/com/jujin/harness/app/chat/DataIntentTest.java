package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 数据维护意图识别（纯函数）：补数 + 代码/全市场 才命中，诊股与闲聊不受影响。 */
class DataIntentTest {

    @Test
    void backfillWithCodeIsDataMaintenance() {
        assertTrue(DataIntent.isDataMaintenance("把 002717 的日线数据补到 2015 年"));
        assertTrue(DataIntent.isDataMaintenance("600519 回填到 2020-01-01"));
        assertTrue(DataIntent.isDataMaintenance("补齐 000001 的历史数据"));
        assertTrue(DataIntent.isDataMaintenance("002717 的数据到哪一天了"));
        assertTrue(DataIntent.isDataMaintenance("600519 数据有多深"));
    }

    @Test
    void backfillWholeMarketIsDataMaintenance() {
        assertTrue(DataIntent.isDataMaintenance("把全市场数据补齐到 2016 年"));
        assertTrue(DataIntent.isDataMaintenance("所有股票的历史数据都补一下"));
        assertTrue(DataIntent.isDataMaintenance("全A 缺口看一下"));
    }

    @Test
    void plainDiagnosisStaysDiagnosis() {
        assertFalse(DataIntent.isDataMaintenance("分析下 600519"));
        assertFalse(DataIntent.isDataMaintenance("诊断 600519"));
        assertFalse(DataIntent.isDataMaintenance("600519 怎么样"));
        assertFalse(DataIntent.isDataMaintenance("帮我看看 002717 的估值"));
    }

    @Test
    void maintenanceWordWithoutCodeOrMarketIsNotEnough() {
        // "缺口"在诊断语境里也会出现，没有代码/全市场就不抢路由
        assertFalse(DataIntent.isDataMaintenance("这个行业的缺口风险怎么看"));
        assertFalse(DataIntent.isDataMaintenance("帮我回填一下"));
        assertFalse(DataIntent.isDataMaintenance(null));
        assertFalse(DataIntent.isDataMaintenance("   "));
    }

    @Test
    void systemHintOnlyWhenMatched() {
        assertNull(DataIntent.systemHint("分析下 600519"));
        String hint = DataIntent.systemHint("把 002717 补到 2015 年");
        assertNotNull(hint);
        assertTrue(hint.contains("data_status"));
        assertTrue(hint.contains("ensure_data"));
        assertTrue(hint.contains("backfill_data"));
        assertTrue(hint.contains("get_job_status"));
        assertFalse(hint.contains("resolve_data"), "提示词不得指挥模型调用未暴露的工具");
        assertTrue(hint.contains("不是诊股"), "必须明确不要做诊断");
    }

    @Test
    void firstCodeExtraction() {
        assertEquals("002717", DataIntent.firstCode("把 002717 的日线数据补到 2015 年"));
        assertNull(DataIntent.firstCode("把全市场补齐"));
    }
}
