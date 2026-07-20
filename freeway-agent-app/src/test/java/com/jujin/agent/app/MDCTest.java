package com.jujin.agent.app;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Quick test to verify Freeway MDC display works.
 */
public class MDCTest {
    private static final Logger LOG = LoggerFactory.getLogger(MDCTest.class);

    public static void main(String[] args) {
        System.out.println("=== Testing Freeway MDC Display ===\n");

        // Test 1: Without MDC
        LOG.info("Log without MDC context");

        // Test 2: With MDC
        MDC.put("code", "600519");
        MDC.put("market", "CN");
        MDC.put("diagId", "abc-123");
        LOG.info("Log with MDC context");
        LOG.warn("Warning with MDC context");

        // Test 3: With extra MDC keys
        MDC.put("node", "TechnicalAnalyst");
        MDC.put("phase", "analysis");
        LOG.info("Log with extended MDC context");

        // Test 4: Clear MDC
        MDC.clear();
        LOG.info("Log after MDC cleared");

        System.out.println("\n=== Test Complete ===");
        System.out.println("Expected: MDC context should appear as [code=600519 market=CN diagId=abc-123]");
    }
}
