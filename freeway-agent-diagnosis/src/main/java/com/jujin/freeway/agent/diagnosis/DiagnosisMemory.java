package com.jujin.freeway.agent.diagnosis;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Simple file-based memory for diagnosis decisions.
 * Stores past decisions and injects lessons into PM prompts.
 *
 * <p>Matches TradingAgents-astock's TradingMemoryLog pattern:
 * store → wait for outcome → reflect → inject past_context.
 */
public final class DiagnosisMemory {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisMemory.class);

    private final Path baseDir;
    private final Map<String, PastEntry> cache = new ConcurrentHashMap<>();

    public record PastEntry(
        String ticker,
        String date,
        String decision,
        int confidence,
        int position,
        String reasoning
    ) {}

    public DiagnosisMemory(Path baseDir) {
        this.baseDir = baseDir.resolve("memory");
        try { Files.createDirectories(this.baseDir); } catch (IOException ignored) {}
        loadAll();
    }

    /** Store a decision for future reference. */
    public void store(String ticker, DiagnosisResult result) {
        if (result == null) return;
        var entry = new PastEntry(
            ticker, result.date(), result.decision().name(),
            result.confidence() != null ? result.confidence().intValue() : 0,
            result.position() != null ? result.position().intValue() : 0,
            result.reasoning()
        );
        cache.put(key(ticker), entry);
        save(ticker, entry);
    }

    /** Get past context for PM prompt injection. */
    public String getPastContext(String ticker) {
        var entry = cache.get(key(ticker));
        if (entry == null) return "";
        return "上次决策 (" + entry.date() + "): "
            + entry.decision() + " (置信度 " + entry.confidence()
            + ", 仓位 " + entry.position() + "%)\n"
            + "理由: " + (entry.reasoning() != null
                ? entry.reasoning().substring(0, Math.min(200, entry.reasoning().length()))
                : "无") + "\n";
    }

    /** Get past context formatted for PM prompt. */
    public String getPastContextForPrompt(String ticker) {
        String ctx = getPastContext(ticker);
        if (ctx.isBlank()) return "";
        return """
        **Lessons from prior decisions and outcomes:**
        You previously analyzed %s. Here is your prior decision:

        %s

        Review this prior analysis. If the market situation has changed,
        explain why you are adjusting (or maintaining) your view.
        """.formatted(ticker, ctx);
    }

    // ── File I/O ──────────────────────────────────────────

    private void loadAll() {
        try (var files = Files.list(baseDir)) {
            files.filter(f -> f.toString().endsWith(".json")).forEach(f -> {
                try {
                    String ticker = f.getFileName().toString().replace(".json", "");
                    String json = Files.readString(f);
                    JsonObject obj = JsonUtils.parseObject(json);
                    if (obj != null) {
                        cache.put(key(ticker), new PastEntry(
                            ticker,
                            obj.getString("date"),
                            obj.getString("decision"),
                            obj.getInt("confidence") != null ? obj.getInt("confidence") : 0,
                            obj.getInt("position") != null ? obj.getInt("position") : 0,
                            obj.getString("reasoning")
                        ));
                    }
                } catch (Exception ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private void save(String ticker, PastEntry entry) {
        try {
            var m = new LinkedHashMap<String, Object>();
            m.put("ticker", entry.ticker());
            m.put("date", entry.date());
            m.put("decision", entry.decision());
            m.put("confidence", entry.confidence());
            m.put("position", entry.position());
            m.put("reasoning", entry.reasoning());
            Files.writeString(
                baseDir.resolve(ticker + ".json"),
                JsonUtils.stringify(m)
            );
        } catch (IOException e) {
            LOG.warn("Failed to save memory for {}", ticker, e);
        }
    }

    private static String key(String ticker) {
        return ticker.toUpperCase();
    }
}
