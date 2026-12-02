package com.jujin.harness.diagnosis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;

import static org.junit.jupiter.api.Assertions.*;

/** 凭据持有者：热更新、脱敏、空白处理。 */
class LlmRuntimeConfigTest {

    @Test
    void configuredOnlyWithNonBlankKey() {
        assertFalse(new LlmRuntimeConfig("", null, null, false).configured());
        assertFalse(new LlmRuntimeConfig("   ", null, null, false).configured());
        assertTrue(new LlmRuntimeConfig("sk-test-123456", null, null, false).configured());
    }

    @Test
    void baseUrlFallsBackToDefault() {
        assertEquals("https://api.deepseek.com/v1",
            new LlmRuntimeConfig("k", "  ", null, false).baseUrl());
    }

    @Test
    void updateHotSwapsKeyAndBaseUrl() {
        var creds = new LlmRuntimeConfig("old-key-123", "https://a.example/v1", null, false);
        creds.update("new-key-4567", "https://b.example/v1");
        assertEquals("new-key-4567", creds.apiKey());
        assertEquals("https://b.example/v1", creds.baseUrl());
        assertTrue(creds.configured());
    }

    @Test
    void blankBaseUrlKeepsCurrent() {
        var creds = new LlmRuntimeConfig("k", "https://a.example/v1", null, false);
        creds.update("k2", "  ");
        assertEquals("https://a.example/v1", creds.baseUrl());
    }

    @Test
    void maskedKeepsLastFour() {
        assertEquals("…4567", new LlmRuntimeConfig("secret-4567", null, null, false).masked());
        assertEquals("null", new LlmRuntimeConfig("", null, null, false).masked());
    }

    @Test
    void reloadsKeyAndBaseUrlWhenConfigFileChanges(@TempDir Path dir) throws Exception {
        Path cfg = dir.resolve("config.json");
        Files.writeString(cfg, "{\"LLM_API_KEY\":\"sk-old-1111\"}");
        var creds = new LlmRuntimeConfig("sk-old-1111", null, dir, true);
        assertEquals("sk-old-1111", creds.apiKey());

        Files.writeString(cfg,
            "{\"LLM_API_KEY\":\"sk-new-2222\",\"LLM_BASE_URL\":\"https://gw.example/v2\"}");
        // 绕过 1s 节流并确保 mtime 变化可见
        Files.setLastModifiedTime(cfg, FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        Thread.sleep(LlmRuntimeConfig.RELOAD_CHECK_INTERVAL_MS + 50);

        assertEquals("sk-new-2222", creds.apiKey(), "手工改文件后应重读 key");
        assertEquals("https://gw.example/v2", creds.baseUrl(), "baseUrl 同步重读");
    }

    @Test
    void deepseekKeyFallbackAlsoReloads(@TempDir Path dir) throws Exception {
        Path cfg = dir.resolve("config.json");
        Files.writeString(cfg, "{\"LLM_API_KEY\":\"sk-old-1111\"}");
        var creds = new LlmRuntimeConfig("sk-old-1111", null, dir, true);
        Files.writeString(cfg, "{\"DEEPSEEK_API_KEY\":\"sk-ds-3333\"}");
        Files.setLastModifiedTime(cfg, FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        Thread.sleep(LlmRuntimeConfig.RELOAD_CHECK_INTERVAL_MS + 50);
        assertEquals("sk-ds-3333", creds.apiKey());
    }

    @Test
    void thinkingAutoOnlyForSupportedProviders() {
        var openai = new LlmRuntimeConfig("k", "https://api.openai.com/v1", "openai",
            "gpt-4.1-mini", "gpt-4.1", "", "auto", null, false);
        assertFalse(openai.thinkingEnabled(), "auto 对 OpenAI 关闭 thinking 字段");
        assertEquals("openai", openai.providerId());

        var deepseek = new LlmRuntimeConfig("k", "https://api.deepseek.com/v1", "deepseek",
            "m-fast", "m-deep", "", "auto", null, false);
        assertTrue(deepseek.thinkingEnabled());
        assertEquals("m-fast", deepseek.fastModel());
        assertEquals("m-deep", deepseek.thinkingModel(), "thinking 未单独配置时沿用 deep");

        var forced = new LlmRuntimeConfig("k", "https://gw.example/v1", "custom",
            "m-fast", "m-deep", "m-think", "on", null, false);
        assertTrue(forced.thinkingEnabled(), "显式 on 覆盖供应商推断");
        assertEquals("m-think", forced.thinkingModel());
    }

    @Test
    void providerDetectedFromBaseUrlWhenUnset() {
        var c = new LlmRuntimeConfig("k", "https://dashscope.aliyuncs.com/compatible-mode/v1",
            "", "", "", "", "auto", null, false);
        assertEquals("qwen", c.providerId());
    }

    @Test
    void reloadsModelsAndThinkingFromToml(@TempDir Path dir) throws Exception {
        Path toml = dir.resolve("config.toml");
        Files.writeString(toml, """
            LLM_API_KEY = "sk-old"
            LLM_FAST_MODEL = "old-fast"
            """);
        var c = new LlmRuntimeConfig("sk-old", null, dir, true);
        assertEquals("old-fast", c.fastModel());

        Files.writeString(toml, """
            LLM_API_KEY = "sk-new"
            LLM_PROVIDER = "openai"
            LLM_BASE_URL = "https://api.openai.com/v1"
            LLM_FAST_MODEL = "gpt-4.1-mini"
            LLM_DEEP_MODEL = "gpt-4.1"
            LLM_THINKING_MODE = "off"
            """);
        Files.setLastModifiedTime(toml, FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        Thread.sleep(LlmRuntimeConfig.RELOAD_CHECK_INTERVAL_MS + 50);

        assertEquals("sk-new", c.apiKey());
        assertEquals("openai", c.providerId());
        assertEquals("gpt-4.1-mini", c.fastModel());
        assertEquals("gpt-4.1", c.deepModel());
        assertFalse(c.thinkingEnabled(), "TOML 里的 off 生效");
    }

    @Test
    void removedKeysFallBackToStartupSnapshot(@TempDir Path dir) throws Exception {
        Path toml = dir.resolve("config.toml");
        Files.writeString(toml, """
            LLM_API_KEY = "sk-1"
            LLM_FAST_MODEL = "file-fast"
            """);
        var c = new LlmRuntimeConfig("sk-1", null, dir, true);
        assertEquals("file-fast", c.fastModel());

        Files.writeString(toml, "LLM_API_KEY = \"sk-2\"\n");
        Files.setLastModifiedTime(toml, FileTime.fromMillis(System.currentTimeMillis() + 5_000));
        Thread.sleep(LlmRuntimeConfig.RELOAD_CHECK_INTERVAL_MS + 50);

        assertEquals("sk-2", c.apiKey());
        assertEquals(LlmRuntimeConfig.DEFAULT_FAST_MODEL, c.fastModel(),
            "文件删掉模型键 → 回退启动快照，而不是保留上一次的值");
    }

    @Test
    void explicitCredentialsDoNotFollowFile(@TempDir Path dir) throws Exception {
        Path cfg = dir.resolve("config.json");
        Files.writeString(cfg, "{\"LLM_API_KEY\":\"sk-file-9999\"}");
        var creds = new LlmRuntimeConfig("sk-explicit", null, dir, false);
        Thread.sleep(LlmRuntimeConfig.RELOAD_CHECK_INTERVAL_MS + 50);
        assertEquals("sk-explicit", creds.apiKey(), "显式凭据不应被文件覆盖");
    }
}
