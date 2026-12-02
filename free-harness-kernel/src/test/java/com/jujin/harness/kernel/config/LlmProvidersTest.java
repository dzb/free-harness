package com.jujin.harness.kernel.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 供应商目录：核心 id、baseUrl 推断、显式优先。 */
class LlmProvidersTest {

    @Test
    void catalogCoversCoreProviders() {
        for (String id : new String[] {"deepseek", "openai", "moonshot", "zhipu", "qwen",
            "siliconflow", "openrouter", "ollama", "mimo", "custom"}) {
            assertNotNull(LlmProviders.byId(id), id);
        }
        assertTrue(LlmProviders.byId("ollama").keyOptional(), "本地 Ollama 无鉴权");
        assertEquals("https://api.deepseek.com/v1", LlmProviders.byId("deepseek").baseUrl());
    }

    @Test
    void detectsProviderFromBaseUrl() {
        assertEquals("deepseek", LlmProviders.detect("https://api.deepseek.com/v1").id());
        assertEquals("qwen", LlmProviders.detect(
            "https://dashscope.aliyuncs.com/compatible-mode/v1").id());
        assertEquals("ollama", LlmProviders.detect("http://127.0.0.1:11434/v1").id());
        assertEquals("custom", LlmProviders.detect("https://my-gateway.example/v1").id());
    }

    @Test
    void explicitProviderWinsOverBaseUrl() {
        var p = LlmProviders.resolve("openai", "https://api.deepseek.com/v1");
        assertEquals("openai", p.id());
        var detected = LlmProviders.resolve("", "https://api.deepseek.com/v1");
        assertEquals("deepseek", detected.id());
    }
}
