package com.jujin.agent.data.client;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import com.jujin.agent.data.client.NewsClient;
import com.jujin.agent.data.Market;

class NewsClientTest {

    @Test
    void fetchesCNStockNews() throws Exception {
        var client = new NewsClient();
        var articles = client.fetch("600519", "贵州茅台", Market.CN);
        assertNotNull(articles);
        // May be empty if API is down — that's ok (graceful degradation)
        System.out.println("CN news articles: " + articles.size());
        for (var a : articles) {
            System.out.println("  [" + a.source() + "] " + a.date() + " " + a.title());
        }
    }

    @Test
    void fetchesUSStockNews() throws Exception {
        var client = new NewsClient();
        var articles = client.fetch("AAPL", "Apple", Market.US);
        assertNotNull(articles);
        System.out.println("US news articles: " + articles.size());
        for (var a : articles) {
            System.out.println("  [" + a.source() + "] " + a.date() + " " + a.title());
        }
    }

    @Test
    void fetchesHKStockNews() throws Exception {
        var client = new NewsClient();
        var articles = client.fetch("00700", "腾讯控股", Market.HK);
        assertNotNull(articles);
        System.out.println("HK news articles: " + articles.size());
        for (var a : articles) {
            System.out.println("  [" + a.source() + "] " + a.date() + " " + a.title());
        }
    }

    @Test
    void formatArticlesReturnsText() {
        var articles = List.of(
            new NewsClient.NewsArticle("测试标题", "测试摘要内容", "测试来源",
                java.time.LocalDate.now(), "http://example.com/test"));
        String text = NewsClient.formatArticles(articles);
        assertNotNull(text);
        assertTrue(text.contains("测试标题"), "Should contain title");
        assertTrue(text.contains("测试来源"), "Should contain source");
        System.out.println("Formatted text:\n" + text);
    }

    @Test
    void handlesEmptyArticles() {
        String text = NewsClient.formatArticles(List.of());
        assertNotNull(text);
        assertTrue(text.contains("暂无"), "Should indicate no news");
        System.out.println("Empty articles text: " + text);
    }

    @Test
    void handlesNullArticles() {
        String text = NewsClient.formatArticles(null);
        assertNotNull(text);
        assertTrue(text.contains("暂无"), "Should handle null gracefully");
    }
}
