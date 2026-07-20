package com.jujin.agent.chat;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for intent classification.
 */
class IntentClassifierTest {

    @Test
    void testDiagnosisIntent() {
        var result = IntentClassifier.classify("茅台怎么看");
        assertEquals(IntentClassifier.Intent.DIAGNOSIS, result.intent());
        assertTrue(result.confidence() > 0.8);
    }

    @Test
    void testDiagnosisWithoutStock() {
        var result = IntentClassifier.classify("帮我分析一下");
        assertEquals(IntentClassifier.Intent.DIAGNOSIS, result.intent());
        assertTrue(result.needsClarification());

        String clarification = IntentClassifier.generateClarification(result);
        assertNotNull(clarification);
        assertTrue(clarification.contains("哪只股票"));
    }

    @Test
    void testSearchNewsIntent() {
        var result = IntentClassifier.classify("搜索白酒相关新闻");
        assertEquals(IntentClassifier.Intent.SEARCH_NEWS, result.intent());
        assertTrue(result.confidence() > 0.8);
    }

    @Test
    void testSearchStockIntent() {
        var result = IntentClassifier.classify("搜索茅台这只股票");
        assertEquals(IntentClassifier.Intent.SEARCH_STOCK, result.intent());
    }

    @Test
    void testGetQuoteIntent() {
        var result = IntentClassifier.classify("茅台现在多少钱");
        assertEquals(IntentClassifier.Intent.GET_QUOTE, result.intent());
        assertTrue(result.confidence() > 0.8);
    }

    @Test
    void testGetQuoteWithoutStock() {
        var result = IntentClassifier.classify("查询行情");
        assertEquals(IntentClassifier.Intent.GET_QUOTE, result.intent());
        assertTrue(result.needsClarification());
    }

    @Test
    void testWatchlistAddIntent() {
        var result = IntentClassifier.classify("把茅台加入自选");
        assertEquals(IntentClassifier.Intent.MANAGE_WATCHLIST, result.intent());
        assertTrue(result.confidence() > 0.8);
    }

    @Test
    void testWatchlistListIntent() {
        var result = IntentClassifier.classify("我的自选股列表");
        assertEquals(IntentClassifier.Intent.MANAGE_WATCHLIST, result.intent());
    }

    @Test
    void testChatIntent() {
        var result = IntentClassifier.classify("你好");
        assertEquals(IntentClassifier.Intent.CHAT, result.intent());
    }

    @Test
    void testClarificationNeeded() {
        var result = IntentClassifier.classify("");
        assertEquals(IntentClassifier.Intent.CLARIFICATION_NEEDED, result.intent());

        String clarification = IntentClassifier.generateClarification(result);
        assertNotNull(clarification);
        assertTrue(clarification.contains("诊股"));
    }

    @Test
    void testEntityExtraction() {
        var result = IntentClassifier.classify("帮我看看600519和AAPL");

        var entities = result.entities();
        assertTrue(entities.containsKey("stocks"));

        @SuppressWarnings("unchecked")
        var stocks = (java.util.List<String>) entities.get("stocks");
        assertEquals(2, stocks.size());
        assertTrue(stocks.contains("600519"));
        assertTrue(stocks.contains("AAPL"));
    }

    @Test
    void testMultipleIntents() {
        // When multiple patterns match, most specific wins
        var result = IntentClassifier.classify("搜索茅台的新闻");
        assertEquals(IntentClassifier.Intent.SEARCH_NEWS, result.intent());
    }

    @Test
    void testConfidenceScore() {
        // With stock code: high confidence
        var withStock = IntentClassifier.classify("600519怎么看");
        assertTrue(withStock.confidence() > 0.8);

        // Without stock code: lower confidence
        var withoutStock = IntentClassifier.classify("帮我分析");
        assertTrue(withoutStock.confidence() < 0.6);
        assertTrue(withoutStock.needsClarification());
    }
}
