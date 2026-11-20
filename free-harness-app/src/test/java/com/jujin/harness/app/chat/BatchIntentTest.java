package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 批量分析意图识别（纯函数）。 */
class BatchIntentTest {

    @Test
    void detectsBatchAnalysisPhrases() {
        for (String msg : new String[]{
            "把自选股批量分析一下",
            "批量诊断一下我的自选",
            "全部自选都跑一遍",
            "自选股都分析一下",
            "逐个分析一下我的持仓",
            "批量跑一遍自选",
            "把自选全部分析一遍"}) {
            assertTrue(BatchIntent.isBatchAnalysis(msg), msg);
        }
    }

    @Test
    void ignoresSingleStockAndRecommendationRequests() {
        for (String msg : new String[]{
            "推荐几只股票", "有什么推荐", "分析一下 600519", "茅台怎么样",
            "帮我批量", "自选股有哪些", null, "", "  "}) {
            assertFalse(BatchIntent.isBatchAnalysis(msg), String.valueOf(msg));
        }
    }

    @Test
    void systemHintOnlyWhenMatched() {
        assertNull(BatchIntent.systemHint("推荐几只股票"));
        String hint = BatchIntent.systemHint("把自选股批量分析一下");
        assertNotNull(hint);
        assertTrue(hint.contains("batch_analyze"));
        assertTrue(hint.contains("skippedToday"), "要说明会跳过今日已诊");
        assertTrue(hint.contains("get_batch_status"));
    }
}
