package com.jujin.harness.diagnosis;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import static org.junit.jupiter.api.Assertions.*;

/** Slow local providers must be able to extend the per-request timeout; default stays 120s. */
class LlmRequestTimeoutConfigTest {
    @Test
    void timeoutIsConfigurableAndClampedWithSafeDefault() {
        try {
            HttpLlmClient.configureRequestTimeout(600);
            assertEquals(Duration.ofSeconds(600), HttpLlmClient.configuredRequestTimeout());
            HttpLlmClient.configureRequestTimeout(99_999);
            assertEquals(Duration.ofSeconds(3600), HttpLlmClient.configuredRequestTimeout());
            HttpLlmClient.configureRequestTimeout(0);
            assertEquals(Duration.ofSeconds(120), HttpLlmClient.configuredRequestTimeout());
        } finally {
            HttpLlmClient.configureRequestTimeout(120);
        }
    }
}
