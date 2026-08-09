package com.jujin.agent.data.db;

import com.jujin.agent.data.DataUtils;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Date-keyed fund flow cache for point-in-time backtest replay.
 * Files: {@code ~/.free-agent/market/fundflow/{code}.jsonl}
 * Each line: {"date":"2026-06-25","content":"..."}
 *
 * <p>Writes are serialized via single-thread executor to prevent line interleaving.
 */
public final class FundFlowCache extends JsonlCacheBase {

    private static final Logger LOG = LoggerFactory.getLogger(FundFlowCache.class);

    private final Path dir;

    /** 每代码资金流缓存行数上限 — 快照语义，约 8 个月滚动窗口。 */
    private static final int MAX_FUNDFLOW_LINES = 200;

    @com.jujin.freeway.ioc.annotation.Inject
    public FundFlowCache(@com.jujin.freeway.ioc.annotation.Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve("market/fundflow");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    /** Append fund flow data for a stock on a specific date. 滚动保留最新 {@value #MAX_FUNDFLOW_LINES} 行。 */
    public void append(String code, String content, LocalDate date) {
        if (content == null || content.isBlank()) return;

        String line = "{\"date\":\"" + date + "\",\"content\":\""
            + DataUtils.escapeJson(content) + "\"}";
        appendRollingAsync(file(code), List.of(line), MAX_FUNDFLOW_LINES);
    }

    /** Earliest fund flow date. Empty if no cache file. */
    public Optional<LocalDate> earliestDate(String code) {
        Path f = file(code);
        if (!Files.exists(f)) return Optional.empty();
        try {
            for (String line : Files.readAllLines(f)) {
                line = line.strip();
                if (line.isBlank()) continue;
                JsonObject obj = JsonUtils.parseObject(line);
                String ds = obj.getString("date");
                if (ds != null) return Optional.of(LocalDate.parse(ds));
            }
        } catch (Exception ignored) {}
        return Optional.empty();
    }

    /** Query fund flow data as-of a specific date. */
    public List<String> query(String code, LocalDate asOf) {
        var results = new ArrayList<String>();
        Path f = file(code);
        if (!Files.exists(f)) return results;
        try (var lines = Files.lines(f)) {
            var it = lines.iterator();
            while (it.hasNext()) {
                String line = it.next().strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    String ds = obj.getString("date");
                    if (ds != null && !LocalDate.parse(ds).isAfter(asOf))
                        results.add(obj.getString("content"));
                } catch (Exception ignored) {}
            }
        } catch (IOException e) {
            LOG.warn("FundFlowCache query failed for {}: {}", code, e.getMessage());
        }
        return results;
    }

    private Path file(String code) { return dir.resolve(code + ".jsonl"); }
}
