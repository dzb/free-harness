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
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Date-keyed fund flow cache for point-in-time backtest replay.
 * Files: {@code ~/.freeway-agent/market/fundflow/{code}.jsonl}
 * Each line: {"date":"2026-06-25","content":"..."}
 */
public final class FundFlowCache {

    private static final Logger LOG = LoggerFactory.getLogger(FundFlowCache.class);

    private final Path dir;

    public FundFlowCache(Path baseDir) {
        this.dir = baseDir.resolve("market/fundflow");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    /** Append fund flow data for a stock on a specific date. */
    public void append(String code, String content, LocalDate date) {
        if (content == null || content.isBlank()) return;
        try {
            String line = "{\"date\":\"" + date + "\",\"content\":\""
                + DataUtils.escapeJson(content) + "\"}\n";
            Files.writeString(file(code), line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            LOG.warn("FundFlowCache append failed for {}: {}", code, e.getMessage());
        }
    }

    /** Query fund flow data as-of a specific date. */
    public List<String> query(String code, LocalDate asOf) {
        var results = new ArrayList<String>();
        Path f = file(code);
        if (!Files.exists(f)) return results;
        try {
            for (String line : Files.readAllLines(f)) {
                line = line.strip();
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
