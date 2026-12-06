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

    /** 持久化完整的回测结果。 @return 结果文件路径（回测历史表的指针用） */
    public String persist(BacktestResult result) {
        try {
            Files.createDirectories(outputDir);

            var json = JsonUtils.toJson(result.toJson());
            var cfg = result.config();
            var now = com.jujin.harness.market.TimeUtils.nowCnDateTime().format(TS_FMT);
            var metrics = result.metrics();

            // 1. 带时间戳 + 随机短 id 的结果文件。秒级时间戳在同一秒内并发/连续跑两次
            //    会互相覆盖；原子写保证崩溃时不会留下半份 JSON。
            String runSuffix = java.util.UUID.randomUUID().toString().substring(0, 8);
            Path jsonPath = outputDir.resolve("result_" + now + "_" + runSuffix + ".json");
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
            Files.writeString(outputDir.resolve("log.jsonl"), logLine,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);

            return jsonPath.toString();
        } catch (IOException e) {
            throw new RuntimeException("Failed to persist backtest result", e);
        }
    }
}
