package com.jujin.harness.diagnosis.memory;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 轮次 7 去 role_ 前缀的**历史读兼容**钉子：旧 memory/JSONL 里 reports.role
 * 仍带 {@code role_} 前缀，新代码按裸 id（market/fundamentals…）查询——
 * 读侧两侧归一后才比对，否则老股票的复盘记忆全断。
 */
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DiagnosisMemoryRoleCompatTest {

    private String previousDataDir;

    @BeforeEach
    void saveDataDir() {
        previousDataDir = System.getProperty("harness.data.dir");
    }

    @AfterEach
    void restoreDataDir() {
        if (previousDataDir == null) System.clearProperty("harness.data.dir");
        else System.setProperty("harness.data.dir", previousDataDir);
    }

    private static String reports(String role) {
        return "[{\"role\":\"" + role + "\",\"summary\":\"历史复盘报告正文\",\"sentiment\":\"bullish\"}]";
    }

    private static DiagnosisMemory.PastEntry entry(String reportsJson) {
        return new DiagnosisMemory.PastEntry("600519", "value", "CN", "2026-11-01",
            "HOLD", 60, 10, "reason", false, "1.0%", "0.5%", "3d", "反思", reportsJson);
    }

    @Test
    void legacyPrefixedRoleStillMatches(@TempDir Path dir) {
        System.setProperty("harness.data.dir", dir.toString());
        var mem = new DiagnosisMemory(50);
        mem.cache.put("600519_value", entry(reports("role_market")));
        String ctx = mem.getAnalystContextForPrompt("600519", "analyst_technical");
        assertTrue(ctx.contains("历史复盘报告正文"),
            "旧前缀 role_market 必须能被新裸 id market 命中（读侧归一）");
    }

    @Test
    void newBareRoleMatches(@TempDir Path dir) {
        System.setProperty("harness.data.dir", dir.toString());
        var mem = new DiagnosisMemory(50);
        mem.cache.put("600519_value", entry(reports("analyst_technical")));
        String ctx = mem.getAnalystContextForPrompt("600519", "analyst_technical");
        assertTrue(ctx.contains("历史复盘报告正文"));
    }

    @Test
    void unrelatedRoleStillMisses(@TempDir Path dir) {
        System.setProperty("harness.data.dir", dir.toString());
        var mem = new DiagnosisMemory(50);
        mem.cache.put("600519_value", entry(reports("role_news")));
        assertEquals("", mem.getAnalystContextForPrompt("600519", "analyst_technical"),
            "归一不得过度匹配（news ≠ market）");
    }
}
