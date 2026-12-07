package com.jujin.harness.backtest.report;

import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.engine.BacktestResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BacktestResultWriterTest {

    @TempDir
    Path dataRoot;

    @Test
    void runIdNamesResultFileAndPayload() throws Exception {
        var writer = new BacktestResultWriter(dataRoot);
        var cfg = BacktestConfig.standard(LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 9));
        var result = new BacktestResult(cfg, "momentum", List.of(), BacktestMetrics.EMPTY);
        var persisted = writer.persistWithDigest(result, "bt-abc/1");
        assertTrue(persisted.path().contains("bt-abc_1"), persisted.path());
        assertTrue(Files.readString(Path.of(persisted.path())).contains("\"runId\":\"bt-abc/1\""));
        var fallback = writer.persistWithDigest(result, "///");
        assertFalse(fallback.path().endsWith("_.json"), "全非法 runId 必须回退 UUID");
    }

    @Test
    void persistedDigestMatchesFileBytes() throws Exception {
        var writer = new BacktestResultWriter(dataRoot);
        var cfg = BacktestConfig.standard(LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 9));
        var result = new BacktestResult(cfg, "momentum", List.of(), BacktestMetrics.EMPTY);

        var persisted = writer.persistWithDigest(result);
        var digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(Files.readAllBytes(Path.of(persisted.path())));
        var sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        assertEquals(sb.toString(), persisted.sha256(), "返回摘要必须与落盘内容一致");
        assertTrue(Files.readString(dataRoot.resolve("outputs/backtest/log.jsonl"))
            .contains(persisted.sha256()), "运行日志也应带内容摘要");
    }

    @Test
    void consecutiveRunsInSameSecondGetDistinctFiles() throws Exception {
        var writer = new BacktestResultWriter(dataRoot);
        var cfg = BacktestConfig.standard(LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 9));
        var result = new BacktestResult(cfg, "momentum", List.of(), BacktestMetrics.EMPTY);

        // 两次连续持久化很可能落在同一秒：文件名必须仍唯一，不能互相覆盖
        Path first = Path.of(writer.persist(result));
        Path second = Path.of(writer.persist(result));

        assertNotEquals(first, second, "同一秒的两次回测不得写同一个结果文件");
        assertTrue(Files.exists(first));
        assertTrue(Files.exists(second));

        Path outDir = dataRoot.resolve("outputs/backtest");
        try (var files = Files.list(outDir)) {
            assertEquals(2, files.filter(p -> p.getFileName().toString().endsWith(".json")
                && p.getFileName().toString().startsWith("result_")).count());
        }
        try (var files = Files.list(outDir)) {
            assertEquals(0, files.filter(p -> p.getFileName().toString().endsWith(".tmp")).count(),
                "原子写不得留下临时文件");
        }
    }
}
