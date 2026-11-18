package com.jujin.harness.market.web;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** DeepSeek search 响应解析与 WebToolsService 输出格式锚点（离线）。 */
class DeepSeekSearchBackendTest {

    private static final String SAMPLE = """
        {"results":[
          {"title":"贵州茅台三季报点评","url":"https://finance.eastmoney.com/a/1.html",
           "snippet":"短摘要","summary":"600-800字长摘要给模型阅读",
           "date":"2026-11-01T08:00:00Z","site_name":"东方财富",
           "rerank_score":2.1,"authority":3},
          {"title":"低分结果","url":"https://b.example.com/x",
           "snippet":"低分","rerank_score":0.4,"authority":1}
        ]}""";

    @Test
    void parsesScoresAndMeta() throws Exception {
        var out = WebToolsService.parseDeepSeek(SAMPLE);
        assertEquals(2, out.size());
        var first = out.get(0);
        assertEquals("贵州茅台三季报点评", first.title());
        assertEquals("东方财富", first.siteName());
        assertEquals(2.1, first.rerankScore());
        assertEquals(3, first.authority());
        assertEquals("2026-11-01T08:00:00Z", first.date());
        assertNotNull(first.summary());
    }

    @Test
    void formatResultsMarksAuthorityAndQuality() throws Exception {
        var out = WebToolsService.parseDeepSeek(SAMPLE);
        String text = WebToolsService.formatResults("deepseek", out, false);
        assertTrue(text.contains("[极权威]"), "authority>=3 应标注");
        assertTrue(text.contains("[优质]"), "rerank>=1.5 应标注");
        assertTrue(text.contains("东方财富"));
        assertTrue(text.contains("https://finance.eastmoney.com/a/1.html"));
    }

    @Test
    void lowConfidenceFallbackIsLabeled() throws Exception {
        var out = WebToolsService.parseDeepSeek(SAMPLE);
        String text = WebToolsService.formatResults("ddg", out, true);
        assertTrue(text.contains("低置信兜底"));
    }

    @Test
    void authErrorIsApiUnavailable() throws Exception {
        var backend = new DeepSeekSearchBackend(
            com.jujin.harness.market.http.HttpClientFacade.defaultInstance(), "k", null);
        String resp = """
            {"error":{"message":"Authentication Fails","type":"authentication_error",
             "param":null,"code":"invalid_request_error"}}""";
        assertThrows(DeepSeekSearchBackend.ApiUnavailableException.class,
            () -> backend.parse(resp));
    }
}
