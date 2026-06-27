package com.jujin.agent.analysis;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Named;
import com.jujin.freeway.ioc.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * File-based diagnosis memory with Phase B deferred reflection.
 *
 * <p>Phase A (store): after diagnosis, mark decision as pending.
 * Phase B (resolve): on next same-ticker diagnosis, fetch actual returns,
 *   generate LLM reflection, store resolved entry.
 *
 * <p>Matches TradingAgents-astock's TradingMemoryLog: append-only markdown
 * log with [date | ticker | rating | raw% | alpha% | Nd] tags.
 */
public final class DiagnosisMemory {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisMemory.class);
    private final int maxEntries;
    private final Path baseDir;
    private final Map<String, PastEntry> cache = new ConcurrentHashMap<>();

    public record PastEntry(
        String ticker, String date, String decision,
        int confidence, int position, String reasoning,
        boolean pending, String rawReturn, String alphaReturn, String holdingDays,
        String reflection
    ) {}

    /** Outcome of a resolved decision. */
    public record Outcome(double rawReturn, double alphaReturn, int holdingDays, String reflection) {}

    public DiagnosisMemory(@Named("appDir") Path baseDir,
                           @Value("${MEMORY_MAX_ENTRIES:50}") int maxEntries) {
        this.maxEntries = maxEntries;
        this.baseDir = baseDir.resolve("market/memory");
        try { Files.createDirectories(this.baseDir); } catch (IOException ignored) {}
        loadAll();
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase A: Store
    // ═══════════════════════════════════════════════════════════════

    /** Store a pending decision for future reflection. Auto-rotates old entries. */
    public void markPending(String ticker, DiagnosisResult result) {
        if (result == null) return;
        var entry = new PastEntry(
            ticker, result.date(), result.decision().name(),
            result.confidence() != null ? result.confidence().intValue() : 0,
            result.position() != null ? result.position().intValue() : 0,
            result.reasoning(),
            true, null, null, null, null
        );
        cache.put(key(ticker), entry);
        save(ticker, entry);
        rotate();
    }

    /**
     * Prune oldest resolved entries when total exceeds maxEntries. Pending entries never pruned.
     */
    private void rotate() {
        var entries = new ArrayList<>(cache.values());
        long resolvedCount = entries.stream().filter(e -> !e.pending()).count();
        if (resolvedCount <= maxEntries) return;

        // Sort resolved entries by date (oldest first), drop the excess
        var resolved = entries.stream().filter(e -> !e.pending())
            .sorted(Comparator.comparing(PastEntry::date))
                .toList();
        int toDrop = (int) (resolvedCount - maxEntries);
        for (int i = 0; i < toDrop && i < resolved.size(); i++) {
            var e = resolved.get(i);
            cache.remove(key(e.ticker()));
            try { Files.deleteIfExists(baseDir.resolve(e.ticker() + ".json")); }
            catch (IOException ignored) {}
        }
        LOG.info("Memory rotation: dropped {} oldest entries, {} remain", toDrop, cache.size());
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase B: Resolve (called before next diagnosis)
    // ═══════════════════════════════════════════════════════════════

    /** Get pending entries that need resolution. */
    public Optional<PastEntry> getPending(String ticker) {
        var e = cache.get(key(ticker));
        return (e != null && e.pending()) ? Optional.of(e) : Optional.empty();
    }

    /**
     * Resolve a pending entry with actual outcomes. Thread-safe.
     * @param outcome raw return, alpha, holding days, and reflection text
     */
    public void resolve(String ticker, Outcome outcome) {
        var old = cache.get(key(ticker));
        if (old == null || !old.pending()) return;
        String rawFmt = String.format("%+.1f%%", outcome.rawReturn() * 100);
        String alphaFmt = String.format("%+.1f%%", outcome.alphaReturn() * 100);
        var resolved = new PastEntry(
            old.ticker(), old.date(), old.decision(),
            old.confidence(), old.position(), old.reasoning(),
            false, rawFmt, alphaFmt, outcome.holdingDays() + "d",
            outcome.reflection()
        );
        cache.put(key(ticker), resolved);
        save(ticker, resolved);
    }

    // ═══════════════════════════════════════════════════════════════
    // Prompt injection
    // ═══════════════════════════════════════════════════════════════

    /** Get past context for PM prompt — includes resolved reflections. */
    public String getPastContextForPrompt(String ticker) {
        var entry = cache.get(key(ticker));
        if (entry == null) return "";

        if (entry.pending()) {
            return "上次决策 (" + entry.date() + "): **" + entry.decision()
                + "** (置信度 " + entry.confidence() + "%) — 结果尚未揭晓\n";
        }

        return """
        **Lessons from prior decisions and outcomes:**
        上次分析 %s (%s): **%s** (置信度 %d%%)
        实际收益: %s | Alpha: %s | 持仓: %s
        反思: %s

        请结合上次的经验教训做出本次决策。
        """.formatted(ticker, entry.date(), entry.decision(), entry.confidence(),
            entry.rawReturn(), entry.alphaReturn(), entry.holdingDays(),
            entry.reflection() != null ? entry.reflection() : "无");
    }

    /** Get past context with cross-ticker lessons. Same-ticker (up to 3) + cross-ticker (up to 3). */
    public String getPastContextFull(String ticker) {
        var allEntries = loadAllEntries();
        if (allEntries.isEmpty()) return "";

        // Split into same-ticker and cross-ticker
        var same = new ArrayList<PastEntry>();
        var cross = new ArrayList<PastEntry>();
        String k = key(ticker);
        for (var e : allEntries) {
            if (e.pending()) continue;
            if (key(e.ticker()).equals(k)) same.add(e);
            else cross.add(e);
        }

        // Reverse: most recent first
        java.util.Collections.reverse(same);
        java.util.Collections.reverse(cross);

        StringBuilder sb = new StringBuilder();
        if (!same.isEmpty()) {
            sb.append("**Prior analyses of ").append(ticker).append(" (most recent first):**\n");
            int n = Math.min(same.size(), 3);
            for (int i = 0; i < n; i++) {
                sb.append(formatFull(same.get(i))).append("\n");
            }
        }
        if (!cross.isEmpty()) {
            sb.append("**Cross-ticker lessons from other stocks:**\n");
            int n = Math.min(cross.size(), 3);
            for (int i = 0; i < n; i++) {
                sb.append(formatReflectionOnly(cross.get(i))).append("\n");
            }
        }
        return sb.toString();
    }

    private String formatFull(PastEntry e) {
        return String.format("[%s | %s | %s | %s | %s | %s]\n决策: %s\n反思: %s",
            e.date(), e.ticker(), e.decision(), e.rawReturn() != null ? e.rawReturn() : "pending",
            e.alphaReturn() != null ? e.alphaReturn() : "-",
            e.holdingDays() != null ? e.holdingDays() : "-",
            e.reasoning() != null && e.reasoning().length() > 200
                ? e.reasoning().substring(0, 200) + "..." : e.reasoning(),
            e.reflection() != null ? e.reflection() : "无");
    }

    private String formatReflectionOnly(PastEntry e) {
        String tag = String.format("[%s | %s | %s | %s]",
            e.date(), e.ticker(), e.decision(), e.rawReturn() != null ? e.rawReturn() : "pending");
        if (e.reflection() != null) return tag + "\n" + e.reflection();
        String preview = e.reasoning() != null ? e.reasoning() : "";
        return tag + "\n" + (preview.length() > 200 ? preview.substring(0, 200) + "..." : preview);
    }

    private List<PastEntry> loadAllEntries() {
        return new ArrayList<>(cache.values());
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
                            obj.getString("date"), obj.getString("decision"),
                            obj.getInt("confidence") != null ? obj.getInt("confidence") : 0,
                            obj.getInt("position") != null ? obj.getInt("position") : 0,
                            obj.getString("reasoning"),
                            Boolean.TRUE.equals(obj.get("pending")),
                            obj.getString("rawReturn"), obj.getString("alphaReturn"),
                            obj.getString("holdingDays"), obj.getString("reflection")
                        ));
                    }
                } catch (Exception e) {
                    LOG.warn("Failed to parse diagnosis memory entry: {}", e.getMessage());
                }
            });
        } catch (IOException ignored) {}
    }

    private void save(String ticker, PastEntry entry) {
        try {
            var m = new LinkedHashMap<String, Object>();
            m.put("ticker", entry.ticker()); m.put("date", entry.date());
            m.put("decision", entry.decision()); m.put("confidence", entry.confidence());
            m.put("position", entry.position()); m.put("reasoning", entry.reasoning());
            m.put("pending", entry.pending());
            if (entry.rawReturn() != null) m.put("rawReturn", entry.rawReturn());
            if (entry.alphaReturn() != null) m.put("alphaReturn", entry.alphaReturn());
            if (entry.holdingDays() != null) m.put("holdingDays", entry.holdingDays());
            if (entry.reflection() != null) m.put("reflection", entry.reflection());
            Files.writeString(baseDir.resolve(ticker + ".json"), JsonUtils.stringify(m));
        } catch (IOException e) {
            LOG.warn("Failed to save memory for {}", ticker, e);
        }
    }

    private static String key(String ticker) {
        return ticker.toUpperCase();
    }
}
