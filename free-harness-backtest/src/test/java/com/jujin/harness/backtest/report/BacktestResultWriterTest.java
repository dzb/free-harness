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
