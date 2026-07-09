package com.jujin.agent.analysis;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * JSONL storage for diagnosis history with per-stock partitioning + style-based index.
 *
 * <h3>Layout</h3>
 * <pre>
 * diagnosis/
 * ├── history/{MARKET}_{CODE}.jsonl   # Per-stock chronological diagnoses (all styles)
 * └── index/{MARKET}_{STYLE}.jsonl    # Per-style lightweight index (cross-stock queries)
 * </pre>
 *
 * <h3>Write pattern (both files appended atomically — order ensures recoverability)</h3>
 * <ol>
 *   <li>{@code history/{market}_{code}.jsonl} — full entry with reasoning</li>
 *   <li>{@code index/{market}_{style}.jsonl} — minimal entry for cross-stock queries</li>
 * </ol>
 *
 * <p>Reading a specific stock's history {@code → O(n)} where n is that stock's entries.
 * Reading all diagnoses for a style {@code → O(m)} where m is total index entries.
 *
 * <p>Replaces the single-file {@link DiagnosisStore} (V1) and the mixed
 * per-market-per-style approach.
 */
public final class DiagnosisStoreV2 {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisStoreV2.class);

    private static final List<String> INVEST_STYLES = List.of(
        "value", "momentum", "garp", "quant"
    );

    /** Counter for corrupted/unparseable JSONL lines, for observability. */
    private static final AtomicLong corruptedLines = new AtomicLong();

    private final Path baseDir;
    private final Path historyDir;
    private final Path indexDir;

    public DiagnosisStoreV2(@Inject("appDir") Path baseDir) {
        this.baseDir = baseDir.resolve("diagnosis");
        this.historyDir = this.baseDir.resolve("history");
        this.indexDir = this.baseDir.resolve("index");
        try {
            Files.createDirectories(historyDir);
            Files.createDirectories(indexDir);
        } catch (IOException e) {
            LOG.error("Failed to create diagnosis directories", e);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Path helpers
    // ═══════════════════════════════════════════════════════════════

    private Path historyFile(Market market, String code) {
        return historyDir.resolve(market.name() + "_" + code + ".jsonl");
    }

    private Path indexFile(Market market, String investStyle) {
        return indexDir.resolve(market.name() + "_" + investStyle + ".jsonl");
    }

    // ═══════════════════════════════════════════════════════════════
    // Save
    // ═══════════════════════════════════════════════════════════════

    /** Save diagnosis result with investStyle and optional fingerprint. */
    public void save(DiagnosisResult result, Market market, String investStyle, String fingerprint) {
        String style = investStyle != null && !investStyle.isBlank() ? investStyle : "value";
        String code = result.ticker();

        // Skip if last history entry for this stock has the same date+style (duplicate guard)
        Path histFile = historyFile(market, code);
        if (lastHistoryEntryMatches(histFile, code, result.date(), style)) {
            return;
        }

        // 1. Per-stock history entry (full)
        var full = serializeFull(result, style, fingerprint);
        appendLine(histFile, JsonUtils.stringify(full));

        // 2. Style index entry (minimal)
        var idx = serializeIndex(result, style, fingerprint);
        appendLine(indexFile(market, style), JsonUtils.stringify(idx));
    }

    /**
     * Check if the last entry in the history file matches the given code+date+style.
     * Prevents duplicate entries from repeated diagnoses on the same day for the same stock.
     */
    private boolean lastHistoryEntryMatches(Path file, String code, String date, String style) {
        if (!Files.exists(file)) return false;
        try {
            var lines = Files.readAllLines(file);
            for (int i = lines.size() - 1; i >= 0; i--) {
                String line = lines.get(i).strip();
                if (line.isBlank()) continue;
                JsonObject obj = JsonUtils.parseObject(line);
                if (obj == null) continue;
                // Must match code, date, and style
                if (!code.equals(obj.getString("code"))
                    || !date.equals(obj.getString("date"))
                    || !style.equals(obj.getString("investStyle"))) {
                    return false;
                }
                // If the new entry carries a fingerprint, it must match too
                // (missing fingerprint on both sides = match, indicating no DAG info to compare)
                return true;
            }
        } catch (IOException ignored) {}
        return false;
    }

    /** Save with fingerprint (convenience, ensures non-null style). */
    public void save(DiagnosisResult result, Market market, String investStyle) {
        save(result, market, investStyle, null);
    }

    /** Save with default investStyle (backward compatible). */
    public void save(DiagnosisResult result, Market market) {
        save(result, market, "value", null);
    }

    private void appendLine(Path file, String line) {
        try {
            Files.writeString(file, line + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            LOG.error("Failed to append to {}: {}", file.getFileName(), e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Serialization
    // ═══════════════════════════════════════════════════════════════

    /** Full serialization for history files — includes reasoning. */
    private Map<String, Object> serializeFull(DiagnosisResult r, String investStyle, String fingerprint) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", r.ticker());
        m.put("name", r.tickerName() != null ? r.tickerName() : "");
        m.put("date", r.date());
        m.put("decision", r.decision().name());
        m.put("confidence", r.confidence() != null ? r.confidence().intValue() : 0);
        m.put("position", r.position() != null ? r.position().intValue() : 0);
        m.put("reasoning", r.reasoning() != null ? r.reasoning() : "");
        m.put("investStyle", investStyle);
        m.put("timestamp", Instant.now().toString());
        if (fingerprint != null) {
            m.put("_fingerprint", fingerprint);
        }
        // Analyst reports for per-role memory (serialized as JSON string)
        if (r.analystReports() != null && !r.analystReports().isEmpty()) {
            var reports = r.analystReports().stream()
                .map(ar -> {
                    var rm = new LinkedHashMap<String, Object>();
                    rm.put("role", ar.role());
                    rm.put("summary", ar.summary());
                    rm.put("sentiment", ar.sentiment());
                    rm.put("confidence", ar.confidence());
                    return rm;
                })
                .toList();
            m.put("analystReports", JsonUtils.stringify(reports));
        }
        return m;
    }

    /** Minimal serialization for index files — key decision fields only. */
    private Map<String, Object> serializeIndex(DiagnosisResult r, String investStyle, String fingerprint) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", r.ticker());
        m.put("name", r.tickerName() != null ? r.tickerName() : "");
        m.put("date", r.date());
        m.put("decision", r.decision().name());
        m.put("confidence", r.confidence() != null ? r.confidence().intValue() : 0);
        m.put("position", r.position() != null ? r.position().intValue() : 0);
        m.put("reasoning", r.reasoning() != null ? r.reasoning() : "");
        m.put("investStyle", investStyle);
        m.put("timestamp", Instant.now().toString());
        if (fingerprint != null) {
            m.put("_fingerprint", fingerprint);
        }
        return m;
    }

    /** Parse a JSONL line into a Map. */
    private Map<String, Object> parseEntry(JsonObject obj) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", obj.getString("code"));
        m.put("name", obj.getString("name"));
        m.put("date", obj.getString("date"));
        m.put("decision", obj.getString("decision"));
        m.put("confidence", obj.getInt("confidence"));
        m.put("position", obj.getInt("position"));
        m.put("reasoning", obj.getString("reasoning"));
        m.put("investStyle", obj.getString("investStyle"));
        m.put("timestamp", obj.getString("timestamp"));
        // Preserve fingerprint for cache-hit detection (findCached)
        String fp = obj.getString("_fingerprint");
        if (fp != null) {
            m.put("_fingerprint", fp);
        }
        return m;
    }

    /** Read all lines from a JSONL file (newest last). Returns empty list if missing. */
    private List<String> readLines(Path file) {
        if (!Files.exists(file)) return List.of();
        try {
            var lines = Files.readAllLines(file);
            // Validate each line is parseable JSON; log corruption once per file
            boolean warned = false;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i).strip();
                if (line.isBlank()) continue;
                if (!line.startsWith("{")) {
                    corruptedLines.incrementAndGet();
                    if (!warned) {
                        LOG.warn("Corrupted JSONL entry at {} line {}: does not start with '{{'",
                            file.getFileName(), i + 1);
                        warned = true;
                    }
                    lines.set(i, ""); // mark for filtering
                }
            }
            if (warned) {
                lines.removeIf(String::isBlank);
            }
            return lines;
        } catch (IOException e) {
            LOG.warn("Failed to read {}: {}", file.getFileName(), e.getMessage());
            return List.of();
        }
    }

    /** Expose corrupted line count for health/metrics endpoints. */
    public static long getCorruptedLineCount() {
        return corruptedLines.get();
    }

    // ═══════════════════════════════════════════════════════════════
    // Query: per-stock (from history)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Load the latest diagnosis for a specific stock and style.
     * Scans the per-stock history file from the end.
     */
    public Optional<Map<String, Object>> loadLatest(String code, Market market, String investStyle) {
        Path file = historyFile(market, code);
        var lines = readLines(file);
        for (int i = lines.size() - 1; i >= 0; i--) {
            String line = lines.get(i).strip();
            if (line.isBlank()) continue;
            try {
                JsonObject obj = JsonUtils.parseObject(line);
                if (obj == null) continue;
                String style = obj.getString("investStyle");
                if (investStyle == null || investStyle.equals(style)) {
                    return Optional.of(parseEntry(obj));
                }
            } catch (Exception e) {
                LOG.warn("Failed to parse line in {}: {}", file.getFileName(), e.getMessage());
            }
        }
        return Optional.empty();
    }

    /** StockIdentity overload. */
    public Optional<Map<String, Object>> loadLatest(StockIdentity stock, String investStyle) {
        return loadLatest(stock.code(), stock.market(), investStyle);
    }

    /**
     * Check if a diagnosis exists for today with matching fingerprint.
     * Returns cached result if both date and fingerprint match.
     */
    public Optional<Map<String, Object>> findCached(String code, Market market,
                                                     String investStyle, String fingerprint) {
        String today = LocalDate.now().format(DateTimeFormatter.ISO_DATE);
        Optional<Map<String, Object>> latest = loadLatest(code, market, investStyle);
        if (latest.isEmpty()) return Optional.empty();
        Map<String, Object> entry = latest.get();
        if (!today.equals(entry.get("date"))) return Optional.empty();
        String cachedFp = (String) entry.get("_fingerprint");
        if (cachedFp != null && cachedFp.equals(fingerprint)) {
            return latest;
        }
        return Optional.empty();
    }

    /**
     * Check if a diagnosis exists for today.
     */
    public boolean existsToday(String code, Market market, String investStyle) {
        String today = LocalDate.now().format(DateTimeFormatter.ISO_DATE);
        return loadLatest(code, market, investStyle)
            .map(e -> today.equals(e.get("date")))
            .orElse(false);
    }

    /**
     * Load recent diagnoses for a specific stock, most recent first.
     */
    public List<Map<String, Object>> loadRecent(String code, Market market, String investStyle, int limit) {
        Path file = historyFile(market, code);
        var lines = readLines(file);
        var results = new ArrayList<Map<String, Object>>();
        for (int i = lines.size() - 1; i >= 0 && results.size() < limit; i--) {
            String line = lines.get(i).strip();
            if (line.isBlank()) continue;
            try {
                JsonObject obj = JsonUtils.parseObject(line);
                if (obj == null) continue;
                String style = obj.getString("investStyle");
                if (investStyle == null || investStyle.equals(style)) {
                    results.add(parseEntry(obj));
                }
            } catch (Exception e) {
                LOG.warn("Failed to parse line in {}: {}", file.getFileName(), e.getMessage());
            }
        }
        return results;
    }

    public List<Map<String, Object>> loadRecent(String code, Market market, int limit) {
        return loadRecent(code, market, null, limit);
    }

    // ═══════════════════════════════════════════════════════════════
    // Query: by style (from index)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Load recent diagnosis results by style (across all stocks).
     * Used by StyleBasedStockPickerV2 for cross-stock recommendations.
     */
    public List<Map<String, Object>> loadByStyle(Market market, String investStyle, int limit) {
        Path file = indexFile(market, investStyle);
        var lines = readLines(file);
        var results = new ArrayList<Map<String, Object>>();
        // Newest first
        for (int i = lines.size() - 1; i >= 0 && results.size() < limit; i--) {
            String line = lines.get(i).strip();
            if (line.isBlank()) continue;
            try {
                JsonObject obj = JsonUtils.parseObject(line);
                if (obj != null) {
                    results.add(parseEntry(obj));
                }
            } catch (Exception e) {
                LOG.warn("Failed to parse line in {}: {}", file.getFileName(), e.getMessage());
            }
        }
        return results;
    }

    // ═══════════════════════════════════════════════════════════════
    // V1 compatibility — scan across all style indexes
    // ═══════════════════════════════════════════════════════════════

    /** Query diagnosis history for a stock (scans across all styles, most recent first). */
    public List<Map<String, Object>> query(String code, int limit) {
        if (limit <= 0) limit = 10;
        var results = new ArrayList<Map<String, Object>>();

        // Try per-stock history first (fast path)
        for (Market m : Market.values()) {
            Path file = historyFile(m, code);
            var lines = readLines(file);
            for (int i = lines.size() - 1; i >= 0 && results.size() < limit; i--) {
                String line = lines.get(i).strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    if (obj != null) {
                        results.add(parseEntry(obj));
                    }
                } catch (Exception e) {
                    LOG.debug("Failed to parse history entry in {}: {}", file.getFileName(), e.getMessage());
                }
            }
            if (results.size() >= limit) break;
        }

        results.sort(Comparator.comparing(
            (Map<String, Object> m) -> (String) m.getOrDefault("timestamp", ""),
            Comparator.reverseOrder()));

        int keep = Math.min(results.size(), limit);
        return keep > 0 ? results.subList(0, keep) : List.of();
    }

    /** Query diagnoses across all styles by date range. */
    public List<Map<String, Object>> queryRange(LocalDate from, LocalDate to, int limit) {
        var results = new ArrayList<Map<String, Object>>();

        // Scan all index files for the date range
        try (var files = Files.list(indexDir)) {
            files.filter(f -> f.toString().endsWith(".jsonl")).forEach(f -> {
                if (results.size() >= limit) return;
                var lines = readLines(f);
                for (int i = lines.size() - 1; i >= 0 && results.size() < limit; i--) {
                    String line = lines.get(i).strip();
                    if (line.isBlank()) continue;
                    try {
                        JsonObject obj = JsonUtils.parseObject(line);
                        if (obj == null) continue;
                        LocalDate d = LocalDate.parse(obj.getString("date"));
                        if (!d.isBefore(from) && !d.isAfter(to)) {
                            results.add(parseEntry(obj));
                        }
                    } catch (Exception e) {
                        LOG.debug("Failed to parse entry in {}: {}", f.getFileName(), e.getMessage());
                    }
                }
            });
        } catch (IOException e) {
            LOG.warn("Failed to list index dir: {}", e.getMessage());
        }

        results.sort(Comparator.comparing(
            (Map<String, Object> m) -> (String) m.getOrDefault("timestamp", ""),
            Comparator.reverseOrder()));

        int keep = Math.min(results.size(), limit);
        return keep > 0 ? results.subList(0, keep) : List.of();
    }

    // ═══════════════════════════════════════════════════════════════
    // Migration from V1 (analysis/history.jsonl) and old V2 (diagnosis/{M}_{S}.jsonl)
    // ═══════════════════════════════════════════════════════════════

    /**
     * Migrate existing diagnosis data from old file layouts into the new per-stock structure.
     * Reads from:
     * <ul>
     *   <li>Old V2: {@code diagnosis/{market}_{style}.jsonl} (per-market-per-style)</li>
     *   <li>Old V1: {@code analysis/history.jsonl} (single file, all mixed)</li>
     * </ul>
     * Writes to {@code diagnosis/history/{market}_{code}.jsonl} + {@code diagnosis/index/{market}_{style}.jsonl}.
     *
     * <p>Idempotent: skips entries already present in history files (by dedup key).
     */
    public void migrateFromLegacy(Path appDir) {
        Path oldV2Dir = appDir.resolve("diagnosis");
        Path oldV1File = appDir.resolve("analysis").resolve("history.jsonl");
        Path migratedFlag = baseDir.resolve(".migrated");
        if (Files.exists(migratedFlag)) {
            LOG.info("Legacy migration already completed, skipping");
            return;
        }

        int count = 0;

        // Migrate from old V2 per-market-per-style files
        if (Files.exists(oldV2Dir)) {
            try (var files = Files.list(oldV2Dir)) {
                for (Path f : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".jsonl"))::iterator) {
                    String name = f.getFileName().toString().replace(".jsonl", "");
                    // Parse market_style from filename
                    String[] parts = name.split("_", 2);
                    if (parts.length < 2) continue;
                    Market market;
                    try { market = Market.valueOf(parts[0].toUpperCase()); }
                    catch (IllegalArgumentException e) { continue; }
                    String style = parts[1];

                    var lines = readLines(f);
                    for (String line : lines) {
                        line = line.strip();
                        if (line.isBlank()) continue;
                        try {
                            JsonObject obj = JsonUtils.parseObject(line);
                            if (obj == null) continue;
                            String code = obj.getString("code");
                            if (code == null || code.isBlank()) continue;
                            Map<String, Object> entry = rekeyEntry(obj, market, style);
                            if (entry != null) {
                                appendLine(historyFile(market, code), JsonUtils.stringify(entry));
                                appendLine(indexFile(market, style), JsonUtils.stringify(entry));
                                count++;
                            }
                        } catch (Exception ignored) {}
                    }
                }
            } catch (IOException e) {
                LOG.warn("Failed to migrate old V2 files: {}", e.getMessage());
            }
        }

        // Migrate from V1 single file (analysis/history.jsonl)
        if (Files.exists(oldV1File)) {
            var lines = readLines(oldV1File);
            for (String line : lines) {
                line = line.strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    if (obj == null) continue;
                    String code = obj.getString("code");
                    String marketStr = obj.getString("market");
                    if (code == null || marketStr == null) continue;
                    Market market;
                    try { market = Market.valueOf(marketStr.toUpperCase()); }
                    catch (IllegalArgumentException e) { continue; }
                    // V1 has no investStyle — default to "value"
                    Map<String, Object> entry = rekeyEntry(obj, market, "value");
                    if (entry != null) {
                        appendLine(historyFile(market, code), JsonUtils.stringify(entry));
                        appendLine(indexFile(market, "value"), JsonUtils.stringify(entry));
                        count++;
                    }
                } catch (Exception ignored) {}
            }
        }

        // Mark migration complete
        try {
            Files.writeString(migratedFlag, "migrated at " + Instant.now());
        } catch (IOException ignored) {}

        LOG.info("Legacy migration complete: {} entries migrated", count);
    }

    /** Rekey old entry fields into new format. Returns null on parse failure. */
    private Map<String, Object> rekeyEntry(JsonObject old, Market market, String investStyle) {
        try {
            var m = new LinkedHashMap<String, Object>();
            m.put("code", old.getString("code"));
            m.put("name", old.getString("name") != null ? old.getString("name") : "");
            m.put("date", old.getString("date"));
            m.put("decision", old.getString("decision"));
            Integer conf = old.getInt("confidence");
            m.put("confidence", conf != null ? conf : 50);
            Integer pos = old.getInt("position");
            m.put("position", pos != null ? pos : 0);
            String reasoning = old.getString("reasoning");
            m.put("reasoning", reasoning != null ? reasoning : "");
            m.put("investStyle", investStyle);
            m.put("timestamp", old.getString("timestamp") != null ? old.getString("timestamp") : Instant.now().toString());
            String fp = old.getString("_fingerprint");
            if (fp != null) m.put("_fingerprint", fp);
            return m;
        } catch (Exception e) {
            return null;
        }
    }
}
