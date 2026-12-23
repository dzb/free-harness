package com.jujin.harness.diagnosis.memory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DiagnosisCalibrationLedgerTest {

    @TempDir Path dir;
    private String previousHome;

    @BeforeEach
    void setUp() {
        previousHome = System.getProperty("harness.home");
        System.setProperty("harness.home", dir.toString());
    }

    @AfterEach
    void tearDown() {
        if (previousHome == null) System.clearProperty("harness.home");
        else System.setProperty("harness.home", previousHome);
    }

    private static DiagnosisMemory.PastEntry entry(String ticker, String style, String decision,
                                                    int confidence, String rawReturn) {
        return new DiagnosisMemory.PastEntry(ticker, style, "CN", "2026-11-01", decision,
            confidence, 10, "reason", false, rawReturn, "0.5%", "3d", "review", null);
    }

    @Test
    void globalLedgerAggregatesDirectionalAccuracyAndBrier() {
        var memory = new DiagnosisMemory(50);
        memory.cache.put("600001_value", entry("600001", "value", "BUY", 80, "5.0%"));
        memory.cache.put("600002_value", entry("600002", "value", "BUY", 60, "-2.0%"));
        memory.cache.put("600003_value", entry("600003", "value", "SELL", 70, "-3.0%"));
        memory.cache.put("600004_momentum", entry("600004", "momentum", "SELL", 30, "1.0%"));
        memory.cache.put("600005_value", entry("600005", "value", "HOLD", 55, "3.0%"));

        var ledger = memory.calibrationLedger(2);
        assertEquals("diagnosis-calibration-v1", ledger.get("schemaVersion"));
        assertEquals(5, ((Number) ledger.get("sampleSize")).intValue());
        assertEquals(4, ((Number) ledger.get("directional")).intValue());
        assertEquals(2, ((Number) ledger.get("wins")).intValue());
        assertEquals(2, ((Number) ledger.get("losses")).intValue());
        assertEquals(1, ((Number) ledger.get("holdCount")).intValue());
        assertEquals(0.5, ((Number) ledger.get("accuracy")).doubleValue(), 1e-9);
        assertEquals(60.0, ((Number) ledger.get("avgConfidence")).doubleValue(), 1e-9);
        assertEquals(0.1, ((Number) ledger.get("calibrationError")).doubleValue(), 1e-9);
        assertEquals(0.145, ((Number) ledger.get("brierScore")).doubleValue(), 1e-9);
        assertEquals(0.6, ((Number) ledger.get("positiveRate")).doubleValue(), 1e-9);
        assertEquals(2, ((List<?>) ledger.get("recentOutcomes")).size());
        assertTrue(((Map<?, ?>) ledger.get("byStyle")).containsKey("momentum"));
        assertFalse(((List<?>) ledger.get("caveats")).isEmpty());
        @SuppressWarnings("unchecked")
        var buckets = (List<Map<String, Object>>) ledger.get("confidenceBuckets");
        assertEquals(4, buckets.size());
    }

    @Test
    void ledgerIsEmptyWhenNoResolvedDecisionExists() {
        var ledger = new DiagnosisMemory(50).calibrationLedger();
        assertEquals(0, ((Number) ledger.get("sampleSize")).intValue());
        assertNull(ledger.get("accuracy"));
        assertTrue(((List<?>) ledger.get("confidenceBuckets")).isEmpty());
    }
}
