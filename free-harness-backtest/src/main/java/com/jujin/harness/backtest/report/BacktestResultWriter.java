package com.jujin.harness.backtest.report;
import com.jujin.harness.backtest.engine.BacktestResult;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.format.DateTimeFormatter;
import java.time.LocalDateTime;


/**
 * 回测结果持久化 — 写 JSON + JSONL。
 */
public final class BacktestResultWriter {

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss");

    private final Path outputDir;

    @Inject
    public BacktestResultWriter(@Inject("dataRoot") Path dataRoot) {
        this.outputDir = dataRoot.resolve("outputs/backtest");
    }

    /** 持久化结果及其内容摘要；路径 + sha256 应一起写入回测运行表。 */
    public record Persisted(String path, String sha256) {}

    /** 持久化完整的回测结果。 @return 结果文件路径（回测历史表的指针用） */
    public String persist(BacktestResult result) {
        return persistWithDigest(result).path();
    }

    /** 以运行 ID 命名结果文件，便于仅凭文件名对齐 job。 */
    public String persist(BacktestResult result, String runId) {
        return persistWithDigest(result, runId).path();
    }

    /** 持久化并返回内容指纹，供实验结果表绑定文件与摘要。 */
    public Persisted persistWithDigest(BacktestResult result) {
        return persistWithDigest(result, null);
    }

    public Persisted persistWithDigest(BacktestResult result, String runId) {
        try {
            Files.createDirectories(outputDir);

            var payload = result.toJson();
            if (runId != null && !runId.isBlank()) payload.put("runId", runId);
            var json = JsonUtils.toJson(payload);
            var cfg = result.config();
            var now = com.jujin.harness.market.TimeUtils.nowCnDateTime().format(TS_FMT);
            var metrics = result.metrics();

            // 1. 带时间戳 + 随机短 id 的结果文件。秒级时间戳在同一秒内并发/连续跑两次
            //    会互相覆盖；原子写保证崩溃时不会留下半份 JSON。
            String runSuffix = runId == null ? ""
                : runId.replaceAll("[^A-Za-z0-9_-]", "_");
            if (runSuffix.isBlank() || runSuffix.replace("_", "").isBlank()) {
                runSuffix = java.util.UUID.randomUUID().toString().substring(0, 8);
            }
            if (runSuffix.length() > 48) runSuffix = runSuffix.substring(0, 48);
            Path jsonPath = outputDir.resolve("result_" + now + "_" + runSuffix + ".json");
            String sha256 = sha256(json);
            com.jujin.harness.kernel.AtomicWrite.write(jsonPath, json);

            // 2. 运行日志（追加摘要）
            var logLine = String.format(
                "{\"strategy\":\"%s\",\"start\":\"%s\",\"end\":\"%s\"," +
                "\"totalReturn\":%.4f,\"annReturn\":%.4f,\"sharpe\":%.2f," +
                "\"maxDrawdown\":%.4f,\"sortino\":%.2f,\"calmar\":%.2f," +
                "\"winRate\":%.3f,\"trades\":%d,\"periods\":%d,\"timestamp\":\"%s\"}\n",
                result.strategyId(), cfg.startDate(), cfg.endDate(),
                metrics.totalReturn(), metrics.annualizedReturn(), metrics.sharpe(),
                metrics.maxDrawdown(), metrics.sortino(), metrics.calmar(),
                metrics.winRate(), metrics.totalTrades(), metrics.totalPeriods(), now);
            logLine = logLine.substring(0, logLine.length() - 2)
                + ",\"resultSha256\":\"" + sha256 + "\"}\n";
            Files.writeString(outputDir.resolve("log.jsonl"), logLine,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);

            return new Persisted(jsonPath.toString(), sha256);
        } catch (IOException e) {
            throw new RuntimeException("Failed to persist backtest result", e);
        }
    }

    private static String sha256(String text) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
