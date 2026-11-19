package com.jujin.harness.diagnosis;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 凭据持有者：热更新、脱敏、空白处理。 */
class LlmCredentialsTest {

    @Test
    void configuredOnlyWithNonBlankKey() {
        assertFalse(new LlmCredentials("", null).configured());
        assertFalse(new LlmCredentials("   ", null).configured());
        assertTrue(new LlmCredentials("sk-test-123456", null).configured());
    }

    @Test
    void baseUrlFallsBackToDefault() {
        assertEquals("https://api.deepseek.com/v1",
            new LlmCredentials("k", "  ").baseUrl());
    }

    @Test
    void updateHotSwapsKeyAndBaseUrl() {
        var creds = new LlmCredentials("old-key-123", "https://a.example/v1");
        creds.update("new-key-4567", "https://b.example/v1");
        assertEquals("new-key-4567", creds.apiKey());
        assertEquals("https://b.example/v1", creds.baseUrl());
        assertTrue(creds.configured());
    }

    @Test
    void blankBaseUrlKeepsCurrent() {
        var creds = new LlmCredentials("k", "https://a.example/v1");
        creds.update("k2", "  ");
        assertEquals("https://a.example/v1", creds.baseUrl());
    }

    @Test
    void maskedKeepsLastFour() {
        assertEquals("…4567", new LlmCredentials("secret-4567", null).masked());
        assertEquals("null", new LlmCredentials("", null).masked());
    }
}
