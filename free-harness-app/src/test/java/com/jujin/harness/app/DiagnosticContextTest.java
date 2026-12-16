package com.jujin.harness.app;

import com.jujin.harness.market.DiagnosticContext;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test DiagnosticContext MDC integration for structured logging.
 */
class DiagnosticContextTest {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosticContextTest.class);

    @Test
    void testSetAndClear() {
        // Initially MDC should be empty
        assertNull(MDC.get("code"));
        assertNull(MDC.get("market"));
        assertNull(MDC.get("diagId"));

        // Set diagnostic context
        DiagnosticContext.set("600519", "CN");

        // Verify MDC values are set
        assertEquals("600519", MDC.get("code"));
        assertEquals("CN", MDC.get("market"));
        assertNotNull(MDC.get("diagId"));
        assertTrue(MDC.get("diagId").length() == 8); // UUID substring

        // Also accessible via DiagnosticContext getters
        assertEquals("600519", DiagnosticContext.getCode());
        assertEquals("CN", DiagnosticContext.getMarket());
        assertNotNull(DiagnosticContext.getDiagnosisId());

        // Clear context
        DiagnosticContext.clear();

        // Verify MDC is cleared
        assertNull(MDC.get("code"));
        assertNull(MDC.get("market"));
        assertNull(MDC.get("diagId"));
    }

    @Test
    void testSetWithDiagnosisId() {
        DiagnosticContext.set("AAPL", "US", "test-123");

        assertEquals("AAPL", DiagnosticContext.getCode());
        assertEquals("US", DiagnosticContext.getMarket());
        assertEquals("test-123", DiagnosticContext.getDiagnosisId());

        DiagnosticContext.clear();
    }

    @Test
    void testRun() {
        // Initially empty
        assertNull(DiagnosticContext.getCode());

        // Run with context - context is set during execution
        DiagnosticContext.run("600519", "CN", () -> {
            assertEquals("600519", DiagnosticContext.getCode());
            assertEquals("CN", DiagnosticContext.getMarket());
            assertNotNull(DiagnosticContext.getDiagnosisId());
            LOG.info("Inside DiagnosticContext.run - MDC should be set");
        });

        // Context is automatically cleared after run
        assertNull(DiagnosticContext.getCode());
        assertNull(DiagnosticContext.getMarket());
    }

    @Test
    void testCustomKeyValuePair() {
        DiagnosticContext.set("600519", "CN");
        DiagnosticContext.put("phase", "analyst");
        DiagnosticContext.put("node", "market-analyst");

        assertEquals("analyst", MDC.get("phase"));
        assertEquals("market-analyst", MDC.get("node"));

        DiagnosticContext.remove("phase");
        assertNull(MDC.get("phase"));
        assertEquals("market-analyst", MDC.get("node"));

        // Clear only clears code/market/diagId, not custom keys
        DiagnosticContext.clear();
        assertNull(MDC.get("code"));
        assertNull(MDC.get("market"));
        assertNull(MDC.get("diagId"));

        // Custom keys remain - need explicit remove
        assertEquals("market-analyst", MDC.get("node"));
        DiagnosticContext.remove("node");
        assertNull(MDC.get("node"));
    }

    @Test
    void testLogging() {
        // Set context and log - MDC values should appear in log output
        DiagnosticContext.set("600519", "CN");
        DiagnosticContext.put("phase", "test");

        assertEquals("600519", MDC.get("code"));
        assertEquals("CN", MDC.get("market"));
        assertEquals("test", MDC.get("phase"));
        LOG.info("Test log with MDC context");
        LOG.warn("Warning with code={} market={}",
            DiagnosticContext.getCode(), DiagnosticContext.getMarket());
        assertEquals("600519", MDC.get("code"), "日志调用不得清掉当前上下文");
        assertEquals("test", MDC.get("phase"));

        DiagnosticContext.clear();
        DiagnosticContext.remove("phase");
        assertNull(MDC.get("code"));
        assertNull(MDC.get("phase"));
    }

    @Test
    void testThreadIsolation() throws InterruptedException {
        // Main thread sets context
        DiagnosticContext.set("600519", "CN");
        assertEquals("600519", DiagnosticContext.getCode());

        // New thread should have empty context
        Thread t = new Thread(() -> {
            assertNull(DiagnosticContext.getCode());
            DiagnosticContext.set("AAPL", "US");
            assertEquals("AAPL", DiagnosticContext.getCode());
            DiagnosticContext.clear();
        });
        t.start();
        t.join();

        // Main thread context should be unchanged
        assertEquals("600519", DiagnosticContext.getCode());

        DiagnosticContext.clear();
    }

    @Test
    void testNullValueHandling() {
        DiagnosticContext.set("600519", "CN");

        // put with null value should not throw
        DiagnosticContext.put("nullable", null);
        assertNull(MDC.get("nullable"));

        // Still has the original context
        assertEquals("600519", DiagnosticContext.getCode());

        DiagnosticContext.clear();
    }
}
