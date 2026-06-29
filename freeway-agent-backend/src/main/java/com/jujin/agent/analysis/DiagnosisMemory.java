package com.jujin.agent.analysis;

import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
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
    /** Side-map: last resolved reflection per ticker (carried across overwrites). */
    private final Map<String, String> lastReflections = new ConcurrentHashMap<>();

    public record PastEntry(
        String ticker, String market, String date, String decision,
        int confidence, int position, String reasoning,
        boolean pending, String rawReturn, String alphaReturn, String holdingDays,
        String reflection, String reportsJson
    ) {}

    /** Outcome of a resolved decision. */
    public record Outcome(double rawReturn, double alphaReturn, int holdingDays, String reflection) {}

    public DiagnosisMemory(@Inject("appDir") Path baseDir,
                           @Value("${MEMORY_MAX_ENTRIES:50}") int maxEntries) {
        this.maxEntries = maxEntries;
        this.baseDir = baseDir.resolve("market/memory");
        try { Files.createDirectories(this.baseDir); } catch (IOException ignored) {}
        loadAll();
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase A: Store
    // ═══════════════════════════════════════════════════════════════

    /** Store a pending decision with analyst reports for per-role memory. */
    public void markPending(String ticker, Market market, DiagnosisResult result) {
        if (result == null) return;
        // Serialize analyst reports for per-role memory
        String reportsJson = null;
        if (result.analystReports() != null && !result.analystReports().isEmpty()) {
            try {
                var list = result.analystReports().stream()
                    .map(r -> {
                        var m = new LinkedHashMap<String, Object>();
                        m.put("role", r.role()); m.put("summary", r.summary());
                        m.put("sentiment", r.sentiment());
                        return m;
                    })
                    .toList();
                reportsJson = JsonUtils.stringify(list);
            } catch (Exception e) {
                LOG.debug("Failed to serialize analyst reports: {}", e.getMessage());
            }
        }
        // Snapshot previous resolved reflection before overwriting (for self-assessment)
        var old = cache.get(key(ticker));
        if (old != null && !old.pending() && old.reflection() != null) {
            lastReflections.put(key(ticker), old.reflection());
        }

        var entry = new PastEntry(
            ticker, market != null ? market.name() : "CN", result.date(), result.decision().name(),
            result.confidence() != null ? result.confidence().intValue() : 0,
            result.position() != null ? result.position().intValue() : 0,
            result.reasoning(),
            true, null, null, null, null, reportsJson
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
            old.ticker(), old.market(), old.date(), old.decision(),
            old.confidence(), old.position(), old.reasoning(),
            false, rawFmt, alphaFmt, outcome.holdingDays() + "d",
            outcome.reflection(), old.reportsJson()
        );
        cache.put(key(ticker), resolved);
        save(ticker, resolved);
        // Also snapshot for self-assessment continuity
        if (outcome.reflection() != null) {
            lastReflections.put(key(ticker), outcome.reflection());
        }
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
        Collections.reverse(same);
        Collections.reverse(cross);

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

    /**
     * Get the previous diagnosis report for a specific analyst role.
     * Returns formatted context with what the analyst predicted and what actually happened.
     */
    public String getAnalystContextForPrompt(String ticker, String role) {
        var entry = cache.get(key(ticker));
        if (entry == null || entry.pending() || entry.reportsJson() == null) return "";

        try {
            var reports = JsonUtils.parseArray(entry.reportsJson());
            if (reports == null) return "";
            for (int i = 0; i < reports.size(); i++) {
                var r = reports.getObject(i);
                if (r == null) continue;
                if (!role.equals(r.getString("role"))) continue;
                String summary = r.getString("summary");
                String sentiment = r.getString("sentiment");
                String rawRet = entry.rawReturn() != null ? entry.rawReturn() : "未知";
                String summaryPreview = summary != null && summary.length() > 120
                    ? summary.substring(0, 120) + "..." : summary;
                return String.format("""
                    【你上次的分析回顾】
                    上次分析 %s (%s):
                    判断: %s
                    情绪: %s
                    实际收益: %s
                    反思: %s
                    请参考上次的判断结果, 做本次分析时保持一致性或修正错误。
                    """.stripIndent(),
                    ticker, entry.date(),
                    summaryPreview != null ? summaryPreview : "无",
                    sentiment != null ? sentiment : "neutral",
                    rawRet,
                    entry.reflection() != null ? entry.reflection() : "无");
            }
        } catch (Exception e) {
            LOG.debug("Failed to parse analyst reports for {} {}: {}", ticker, role, e.getMessage());
        }
        return "";
    }

    /** Get the last resolved reflection for a ticker (for self-assessment continuity). */
    public String getLastReflection(String ticker) {
        return lastReflections.get(key(ticker));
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

    // ═══════════════════════════════════════════════════════════════
    // API queries
    // ═══════════════════════════════════════════════════════════════

    /** List all entries (copy of current cache). Thread-safe. */
    public List<PastEntry> listEntries() {
        return List.copyOf(new ArrayList<>(cache.values()));
    }

    /** Get a single entry by ticker. */
    public PastEntry getEntry(String ticker) {
        return cache.get(key(ticker));
    }

    /** Delete an entry by ticker. Returns true if existed and deleted. */
    public boolean deleteEntry(String ticker) {
        PastEntry removed = cache.remove(key(ticker));
        if (removed != null) {
            try { Files.deleteIfExists(baseDir.resolve(ticker + ".json")); }
            catch (IOException ignored) {}
        }
        return removed != null;
    }

    // ═══════════════════════════════════════════════════════════════
    // Confidence calibration
    // ═══════════════════════════════════════════════════════════════

    /**
     * Compute historical accuracy statistics for a ticker from resolved entries.
     * Returns a map: {wins, losses, total, accuracyRate, avgConfidence, calibrationError}.
     */
    public Map<String, Object> accuracyStats(String ticker) {
        String k = key(ticker);
        int wins = 0, losses = 0, total = 0, confSum = 0;
        for (var e : cache.values()) {
            if (!key(e.ticker()).equals(k) || e.pending()) continue;
            total++;
            confSum += e.confidence();
            if (e.rawReturn() != null) {
                double ret = parseReturn(e.rawReturn());
                // BUY/OVERWEIGHT → positive return = win; SELL/UNDERWEIGHT → negative = win
                boolean isBuy = "BUY".equals(e.decision()) || "OVERWEIGHT".equals(e.decision());
                boolean isSell = "SELL".equals(e.decision()) || "UNDERWEIGHT".equals(e.decision());
                if ((isBuy && ret > 0) || (isSell && ret < 0) || "HOLD".equals(e.decision()))
                    wins++;
                else
                    losses++;
            }
        }
        double rate = total > 0 ? (double) wins / total : 0;
        double avgConf = total > 0 ? (double) confSum / total : 0;
        // Calibration error: |accuracy - avgConfidence/100|
        double calError = total > 0 ? Math.abs(rate - avgConf / 100.0) : 0;
        return Map.of(
            "wins", wins, "losses", losses, "total", total,
            "accuracyRate", String.format("%.0f%%", rate * 100),
            "avgConfidence", String.format("%.0f%%", avgConf),
            "calibrationError", String.format("%.0f%%", calError * 100));
    }

    /** Build calibration context string for PM prompt injection. */
    public String getCalibrationContext(String ticker) {
        var stats = accuracyStats(ticker);
        int total = (int) stats.get("total");
        if (total == 0) return "";
        return String.format("""
            历史决策校准 (积累 %d 次):
            准确率: %s | 平均置信度: %s | 校准误差: %s
            在过往 %d 次决策中, 实际区间收益为正的比例为 %s。
            请根据这一历史记录调整本次置信度, 避免过度自信或不足。
            """,
            total, stats.get("accuracyRate"), stats.get("avgConfidence"),
            stats.get("calibrationError"), total, stats.get("accuracyRate"));
    }

    private static double parseReturn(String raw) {
        if (raw == null || raw.isBlank()) return 0;
        try {
            return Double.parseDouble(raw.replace("%", "").replace("+", ""));
        } catch (NumberFormatException e) { return 0; }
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
                            obj.getString("market"),
                            obj.getString("date"), obj.getString("decision"),
                            obj.getInt("confidence") != null ? obj.getInt("confidence") : 0,
                            obj.getInt("position") != null ? obj.getInt("position") : 0,
                            obj.getString("reasoning"),
                            Boolean.TRUE.equals(obj.get("pending")),
                            obj.getString("rawReturn"), obj.getString("alphaReturn"),
                            obj.getString("holdingDays"), obj.getString("reflection"),
                            obj.getString("reports")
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
            m.put("ticker", entry.ticker()); m.put("market", entry.market());
            m.put("date", entry.date());
            m.put("decision", entry.decision()); m.put("confidence", entry.confidence());
            m.put("position", entry.position()); m.put("reasoning", entry.reasoning());
            m.put("pending", entry.pending());
            if (entry.rawReturn() != null) m.put("rawReturn", entry.rawReturn());
            if (entry.alphaReturn() != null) m.put("alphaReturn", entry.alphaReturn());
            if (entry.holdingDays() != null) m.put("holdingDays", entry.holdingDays());
            if (entry.reflection() != null) m.put("reflection", entry.reflection());
            if (entry.reportsJson() != null) m.put("reports", entry.reportsJson());
            Files.writeString(baseDir.resolve(ticker + ".json"), JsonUtils.stringify(m));
        } catch (IOException e) {
            LOG.warn("Failed to save memory for {}", ticker, e);
        }
    }

    private static String key(String ticker) {
        return ticker.toUpperCase();
    }
}
