package com.jujin.agent.backtest;

import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 回测结果持久化 — 写 JSON + JSONL。
 */
public final class BacktestSerializer {

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss");

    private final Path outputDir;

    public BacktestSerializer(Path appDir) {
        this.outputDir = appDir.resolve("diagnosis/backtest");
    }

    /** 持久化校准结果。 */
    public void persistCalibration(String strategyId, WeightCalibrator.CalibrationResult result) {
        try {
            var f = outputDir.resolve("calibration_" + strategyId + ".json");
            var sb = new StringBuilder("[\n");
            for (int i = 0; i < result.allResults().size(); i++) {
                var r = result.allResults().get(i);
                sb.append(String.format("  {\"weights\":\"%s\",\"sharpe\":%.2f,\"totalReturn\":%.4f,\"maxDrawdown\":%.4f}",
                    r.get("weights"), (Double) r.get("sharpe"),
                    (Double) r.get("totalReturn"), (Double) r.get("maxDrawdown")));
                if (i < result.allResults().size() - 1) sb.append(",");
                sb.append("\n");
            }
            sb.append("]\n");
            Files.writeString(f, sb.toString());
        } catch (IOException e) {
            throw new RuntimeException("Failed to persist calibration", e);
        }
    }

    /** 持久化完整的回测结果。 */
    public void persist(BacktestResult result) {
        try {
            Files.createDirectories(outputDir);

            var json = JsonUtils.stringify(result.toJson());
            var cfg = result.config();
            var now = LocalDateTime.now().format(TS_FMT);
            var metrics = result.metrics();

            // 1. 最新结果（覆盖）
            Files.writeString(outputDir.resolve("latest_result.json"), json);

            // 2. 带时间戳的版本快照
            var verName = String.format("%s_%s_%s_%s.json",
                result.strategyId(), cfg.startDate(), cfg.endDate(), now);
            Files.writeString(outputDir.resolve(verName), json);

            // 3. 运行日志（追加摘要）
            var logLine = String.format(
                "{\"strategy\":\"%s\",\"start\":\"%s\",\"end\":\"%s\"," +
                "\"totalReturn\":%.4f,\"annReturn\":%.4f,\"sharpe\":%.2f," +
                "\"maxDrawdown\":%.4f,\"sortino\":%.2f,\"calmar\":%.2f," +
                "\"winRate\":%.3f,\"trades\":%d,\"periods\":%d,\"timestamp\":\"%s\"}\n",
                result.strategyId(), cfg.startDate(), cfg.endDate(),
                metrics.totalReturn(), metrics.annualizedReturn(), metrics.sharpe(),
                metrics.maxDrawdown(), metrics.sortino(), metrics.calmar(),
                metrics.winRate(), metrics.totalTrades(), metrics.totalPeriods(), now);
            Files.writeString(outputDir.resolve("log.jsonl"), logLine,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);

        } catch (IOException e) {
            throw new RuntimeException("Failed to persist backtest result", e);
        }
    }
}
