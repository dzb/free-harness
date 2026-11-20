package com.jujin.harness.app.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 自选股问法识别（纯函数）：自选管理归 agent 循环，明确推荐仍归推荐流程。 */
class WatchlistIntentTest {

    @Test
    void detectsWatchlistPhrases() {
        for (String msg : new String[]{
            "帮我把自选股列出来",
            "我的自选有哪些",
            "把 601318 加进自选",
            "从自选里删掉 600519",
            "自选列表给我看看"}) {
            assertTrue(WatchlistIntent.isWatchlistRequest(msg), msg);
        }
    }

    @Test
    void explicitRecommendationStillWins() {
        for (String msg : new String[]{
            "推荐几只自选股", "自选里有什么值得买的", "自选股有什么推荐",
            "帮我选股", "推荐几只股票", "有什么推荐"}) {
            assertFalse(WatchlistIntent.isWatchlistRequest(msg), msg);
        }
    }

    @Test
    void batchAnalysisIsNotWatchlistRequest() {
        // 「自选股都分析一下」属批量分析，不能同时塞自选提示（两条指引会打架）
        assertFalse(WatchlistIntent.isWatchlistRequest("自选股都分析一下"));
        assertFalse(WatchlistIntent.isWatchlistRequest("把自选股批量分析一下"));
    }

    @Test
    void systemHintOnlyWhenMatched() {
        assertNull(WatchlistIntent.systemHint("推荐几只股票"));
        String hint = WatchlistIntent.systemHint("帮我把自选股列出来");
        assertNotNull(hint);
        assertTrue(hint.contains("list_watchlist"));
        assertTrue(hint.contains("watchlist_add"));
        assertTrue(hint.contains("watchlist_remove"));
        assertTrue(hint.contains("不要给推荐"));
    }
}
