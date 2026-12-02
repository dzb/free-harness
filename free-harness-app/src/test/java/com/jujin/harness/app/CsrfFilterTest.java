package com.jujin.harness.app;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 同源判断：本机开发允许端口不同，跨站一律拒绝。 */
class CsrfFilterTest {

    @Test
    void sameHostAndPortAllowed() {
        assertTrue(CsrfFilter.sameOrigin("http://localhost:8080", "localhost:8080"));
        assertTrue(CsrfFilter.sameOrigin("http://127.0.0.1:8080", "127.0.0.1:8080"));
    }

    @Test
    void loopbackDifferentPortAllowedForDevProxy() {
        assertTrue(CsrfFilter.sameOrigin("http://localhost:3000", "localhost:8080"));
        assertTrue(CsrfFilter.sameOrigin("http://127.0.0.1:3000", "127.0.0.1:8080"));
    }

    @Test
    void crossSiteRejected() {
        assertFalse(CsrfFilter.sameOrigin("https://evil.example", "localhost:8080"));
        assertFalse(CsrfFilter.sameOrigin("http://localhost.evil.example", "localhost:8080"));
        assertFalse(CsrfFilter.sameOrigin("null", "localhost:8080"));
        assertFalse(CsrfFilter.sameOrigin("http://localhost:3000", "example.com:443"));
    }

    @Test
    void defaultPortsNormalized() {
        assertTrue(CsrfFilter.sameOrigin("https://example.com", "example.com:443"));
        assertTrue(CsrfFilter.sameOrigin("http://example.com:80", "example.com"));
    }
}
