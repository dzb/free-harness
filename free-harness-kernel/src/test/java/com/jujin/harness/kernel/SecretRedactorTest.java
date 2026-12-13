package com.jujin.harness.kernel;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 敏感值脱敏：Bearer/token/api_key/password/sk-/URL 去 query。 */
class SecretRedactorTest {

    @Test
    void redactsCommonSecrets() {
        assertEquals("Authorization: Bearer ***", SecretRedactor.redact("Authorization: Bearer abc.def-123"));
        assertEquals("token=***", SecretRedactor.redact("token=abcdef"));
        assertEquals("api_key=***", SecretRedactor.redact("api_key=sk-abc123"));
        assertEquals("password=*** rest", SecretRedactor.redact("password=secret1 rest"));
        assertEquals("key sk-*** !", SecretRedactor.redact("key sk-abc123456 !"));
    }

    @Test
    void leavesPlainTextAlone() {
        assertEquals("host not allowlisted", SecretRedactor.redact("host not allowlisted"));
        assertNull(SecretRedactor.redact(null));
    }

    @Test
    void urlForLogDropsQueryFragmentAndUserinfo() {
        assertEquals("https://api.example.com/v1/fetch",
            SecretRedactor.urlForLog("https://user:pass@api.example.com/v1/fetch?token=abc#frag"));
        assertEquals("https://api.example.com/",
            SecretRedactor.urlForLog("https://api.example.com/?api_key=secret"));
        assertEquals("", SecretRedactor.urlForLog(null));
    }

    @Test
    void redactsExtendedAndQuotedForms() {
        assertEquals("access_token=***", SecretRedactor.redact("access_token=abc123"));
        assertEquals("refresh_token=***", SecretRedactor.redact("refresh_token=def456"));
        assertEquals("client_secret=***", SecretRedactor.redact("client_secret=xyz"));
        assertEquals("{\"token\":\"***\"}", SecretRedactor.redact("{\"token\":\"sk-live-secret\"}"));
        assertEquals("{\"client_secret\":\"***\",\"a\":1}",
            SecretRedactor.redact("{\"client_secret\":\"abc\",\"a\":1}"));
        assertEquals("https://api.example.com/p?token=***&x=1",
            SecretRedactor.redact("https://api.example.com/p?token=abc&x=1"));
    }
}
