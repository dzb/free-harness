package com.jujin.agent.analysis;

import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Named;
import com.jujin.freeway.ioc.annotation.Symbol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSONL (JSON Lines) storage for diagnosis history.
 * One JSON object per line, append-only, human-readable.
 * Replaces the H2-based DiagnosisRepository.
 */
public final class DiagnosisStore {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisStore.class);

    private final Path file;

    public DiagnosisStore(@Named("appDir") Path baseDir) {
        this.file = baseDir.resolve("analysis").resolve("history.jsonl");
        try { Files.createDirectories(this.file.getParent()); } catch (IOException ignored) {}
    }

    // ── Write ───────────────────────────────────────────

    /** Append a diagnosis result as one JSON line. Includes timestamp for regression comparison. */
    public long save(DiagnosisResult r, Market market) {
        try {
            var m = new LinkedHashMap<String, Object>();
            m.put("code", r.ticker()); m.put("market", market.name());
            m.put("date", r.date()); m.put("decision", r.decision().name());
            m.put("confidence", r.confidence()); m.put("position", r.position());
            m.put("timestamp", DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
            m.put("reasoning", r.reasoning() != null && r.reasoning().length() > 2000
                ? r.reasoning().substring(0, 2000) : r.reasoning());
            String line = JsonUtils.stringify(m) + "\n";
            Files.writeString(file, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            return Files.size(file); // rough count
        } catch (IOException e) {
            LOG.warn("Failed to save diagnosis: {}", e.getMessage());
            return -1;
        }
    }

    // ── Read ────────────────────────────────────────────

    /** Query last N diagnoses for a stock. Most recent first. */
    public List<Map<String, Object>> query(String code, int limit) {
        var results = new ArrayList<Map<String, Object>>();
        if (!Files.exists(file)) return results;
        try {
            var lines = Files.readAllLines(file);
            for (int i = lines.size() - 1; i >= 0 && results.size() < limit; i--) {
                String line = lines.get(i).strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    if (code.equals(obj.getString("code"))) {
                        var m = new LinkedHashMap<String, Object>();
                        m.put("code", obj.getString("code"));
                        m.put("date", obj.getString("date"));
                        m.put("decision", obj.getString("decision"));
                        m.put("confidence", obj.getInt("confidence"));
                        m.put("position", obj.getInt("position"));
                        m.put("timestamp", obj.getString("timestamp"));
                        m.put("reasoning", obj.getString("reasoning"));
                        results.add(m);
                    }
                } catch (Exception e) {
                    LOG.warn("Failed to parse diagnosis history entry: {}", e.getMessage());
                }
            }
        } catch (IOException e) {
            LOG.warn("Failed to read diagnosis history: {}", e.getMessage());
        }
        return results;
    }

    /** Query all diagnoses in a date range. Most recent first. */
    public List<Map<String, Object>> queryRange(LocalDate from, LocalDate to, int limit) {
        var results = new ArrayList<Map<String, Object>>();
        if (!Files.exists(file)) return results;
        try {
            var lines = Files.readAllLines(file);
            for (int i = lines.size() - 1; i >= 0 && results.size() < limit; i--) {
                String line = lines.get(i).strip();
                if (line.isBlank()) continue;
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    LocalDate d = LocalDate.parse(obj.getString("date"));
                    if (!d.isBefore(from) && !d.isAfter(to)) {
                        var m = new LinkedHashMap<String, Object>();
                        m.put("code", obj.getString("code"));
                        m.put("date", obj.getString("date"));
                        m.put("decision", obj.getString("decision"));
                        m.put("confidence", obj.getInt("confidence"));
                        m.put("position", obj.getInt("position"));
                        m.put("timestamp", obj.getString("timestamp"));
                        results.add(m);
                    }
                } catch (Exception e) {
                    LOG.warn("Failed to parse diagnosis history range entry: {}", e.getMessage());
                }
            }
        } catch (IOException e) {
            LOG.warn("Failed to read diagnosis history: {}", e.getMessage());
        }
        return results;
    }
}
