package com.jujin.harness.diagnosis;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 尾随垃圾/前导解释语的 JSON 抢救(政策面"读取错误"根因回归)。 */
class LlmSalvageTest {

    @Test
    void trailingGarbageIsSalvaged() {
        var r = LlmClientDefault.parseJsonSafely(
            "{\"llm_sentiment\":\"neutral\",\"llm_confidence\":52,\"llm_summary\":\"五层核对完成\"}。以上。");
        assertEquals("neutral", r.getString("llm_sentiment"));
        assertEquals(3, r.keySet().size(), "三键完整保留");
    }

    @Test
    void markdownFenceWithTrailingText() {
        var r = LlmClientDefault.parseJsonSafely(
            "```json\n{\"llm_sentiment\":\"bullish\"}\n```\nsome trailing commentary");
        assertEquals("bullish", r.getString("llm_sentiment"));
    }

    @Test
    void trulyGarbageStillFailsClosed() {
        var r = LlmClientDefault.parseJsonSafely("完全不是 JSON, 抱歉我无法完成");
        assertTrue(r.isEmpty(), "救不回时保持旧语义: 空对象 → call() 显式抛错");
    }

    @Test
    void extractRespectsStringsAndEscapes() {
        var obj = LlmNumsLikeEdgeCases();
        assertNotNull(obj);
        assertEquals("a}b", obj.getString("k"));
    }
    private static com.jujin.freeway.commons.json.JsonObject LlmNumsLikeEdgeCases() {
        return LlmClientDefault.extractFirstObject("noise {\"k\":\"a}b\"}x junk");
    }
}
