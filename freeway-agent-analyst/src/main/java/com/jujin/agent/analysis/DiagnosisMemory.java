package com.jujin.agent.analysis;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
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
 * <p>Memory is keyed by ticker + investStyle so decisions made under
 * different investment styles (momentum, value, etc.) are
 * stored and reflected independently.
 */
public final class DiagnosisMemory {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisMemory.class);
    private static final Set<String> KNOWN_INVEST_STYLES =
        Set.of("momentum", "value", "garp", "quant");

    private final int maxEntries;
    private final Path baseDir;
    private final Map<String, PastEntry> cache = new ConcurrentHashMap<>();
    /** Side-map: last resolved reflection per ticker+investStyle (carried across overwrites). */
    private final Map<String, String> lastReflections = new ConcurrentHashMap<>();

    public record PastEntry(
        String ticker, String investStyle, String market, String date, String decision,
        int confidence, int position, String reasoning,
        boolean pending, String rawReturn, String alphaReturn, String holdingDays,
        String reflection, String reportsJson
    ) {}

    /** Outcome of a resolved decision. */
    public record Outcome(double rawReturn, double alphaReturn, int holdingDays, String reflection) {}

    public DiagnosisMemory(@Inject("appDir") Path baseDir,
                           @Value("${MEMORY_MAX_ENTRIES:50}") int maxEntries) {
        this.maxEntries = maxEntries;
        this.baseDir = baseDir.resolve("diagnosis/memory");
        try { Files.createDirectories(this.baseDir); } catch (IOException ignored) {}
        migrateFromOldLocation(baseDir);
        migrateLegacyFiles();
        loadAll();
        loadLastReflections();
    }

    // ═══════════════════════════════════════════════════════════════
    // Path helpers
    // ═══════════════════════════════════════════════════════════════

    private Path lastReflectionsFile() {
        return baseDir.resolve(".last_reflections.json");
    }

    /** One-time migration from old market/memory to diagnosis/memory. */
    private void migrateFromOldLocation(Path appDir) {
        Path oldDir = appDir.resolve("market/memory");
        if (!Files.exists(oldDir)) return;
        boolean hasNewData = false;
        if (Files.exists(baseDir)) {
            try (var files = Files.list(baseDir)) {
                hasNewData = files.findAny().isPresent();
            } catch (IOException ignored) {}
        }
        if (hasNewData) {
            // New location already has data; clean up old
            try { try (var files = Files.list(oldDir)) {
                files.forEach(f -> { try { Files.delete(f); } catch (IOException ignored) {} });
            } } catch (IOException ignored) {}
            try { Files.delete(oldDir); } catch (IOException ignored) {}
            return;
        }
        try {
            Files.createDirectories(baseDir.getParent());
            try (var files = Files.list(oldDir)) {
                for (Path f : (Iterable<Path>) files::iterator) {
                    Files.move(f, baseDir.resolve(f.getFileName()));
                }
            }
            Files.delete(oldDir);
            LOG.info("Migrated memory: {} → {}", oldDir, baseDir);
        } catch (IOException e) {
            LOG.warn("Memory directory migration failed: {}", e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Key helpers
    // ═══════════════════════════════════════════════════════════════

    private static String key(String ticker) {
        return ticker.toUpperCase();
    }

    private static String key(String ticker, String investStyle) {
        return ticker.toUpperCase()
            + (investStyle != null && !investStyle.isBlank() ? "_" + investStyle : "");
    }

    private static String filename(String ticker, String investStyle) {
        return investStyle != null && !investStyle.isBlank()
            ? ticker + "_" + investStyle + ".json"
            : ticker + ".json";
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase A: Store
    // ═══════════════════════════════════════════════════════════════

    /** Store a pending decision with analyst reports for per-role memory. */
    /** StockIdentity 重载。 */
    public void markPending(StockIdentity stock, DiagnosisResult result) {
        markPending(stock.code(), null, stock.market(), result);
    }

    public void markPending(String ticker, Market market, DiagnosisResult result) {
        markPending(ticker, null, market, result);
    }

    /** Store a pending decision with investStyle tag. */
    public void markPending(String ticker, String investStyle, Market market, DiagnosisResult result) {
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
        var old = cache.get(key(ticker, investStyle));
        if (old != null && !old.pending() && old.reflection() != null) {
            lastReflections.put(key(ticker, investStyle), old.reflection());
            saveLastReflections();
        }

        var entry = new PastEntry(
            ticker, investStyle, market != null ? market.name() : "CN", result.date(), result.decision().name(),
            result.confidence() != null ? result.confidence().intValue() : 0,
            result.position() != null ? result.position().intValue() : 0,
            result.reasoning(),
            true, null, null, null, null, reportsJson
        );
        cache.put(key(ticker, investStyle), entry);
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
            cache.remove(key(e.ticker(), e.investStyle()));
            try { Files.deleteIfExists(baseDir.resolve(filename(e.ticker(), e.investStyle()))); }
            catch (IOException ignored) {}
        }
        LOG.info("Memory rotation: dropped {} oldest entries, {} remain", toDrop, cache.size());
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase B: Resolve (called before next diagnosis)
    // ═══════════════════════════════════════════════════════════════

    /** Get pending entries that need resolution (searches all invest styles). */
    public Optional<PastEntry> getPending(String ticker) {
        String k = key(ticker);
        for (var e : cache.values()) {
            if (key(e.ticker()).equals(k) && e.pending()) {
                return Optional.of(e);
            }
        }
        return Optional.empty();
    }

    /**
     * Resolve a pending entry with actual outcomes. Thread-safe.
     * @param outcome raw return, alpha, holding days, and reflection text
     */
    public void resolve(String ticker, Outcome outcome) {
        resolve(ticker, null, outcome);
    }

    /** Resolve a pending entry for a specific investStyle. */
    public void resolve(String ticker, String investStyle, Outcome outcome) {
        var old = cache.get(key(ticker, investStyle));
        if (old == null || !old.pending()) return;
        String rawFmt = String.format("%+.1f%%", outcome.rawReturn() * 100);
        String alphaFmt = String.format("%+.1f%%", outcome.alphaReturn() * 100);
        var resolved = new PastEntry(
            old.ticker(), investStyle, old.market(), old.date(), old.decision(),
            old.confidence(), old.position(), old.reasoning(),
            false, rawFmt, alphaFmt, outcome.holdingDays() + "d",
            outcome.reflection(), old.reportsJson()
        );
        cache.put(key(ticker, investStyle), resolved);
        save(ticker, resolved);
        // Also snapshot for self-assessment continuity
        if (outcome.reflection() != null) {
            lastReflections.put(key(ticker, investStyle), outcome.reflection());
            saveLastReflections();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Prompt injection
    // ═══════════════════════════════════════════════════════════════

    /** Get past context for PM prompt — includes resolved reflections, filtered by investStyle. */
    public String getPastContextForPrompt(String ticker) {
        return getPastContextForPrompt(ticker, null);
    }

    /** Get past context for PM prompt — same investStyle preferred, cross-style as fallback. */
    public String getPastContextForPrompt(String ticker, String investStyle) {
        var entry = cache.get(key(ticker, investStyle));
        if (entry == null && investStyle != null) {
            // Fallback: check any entry for this ticker
            String k = key(ticker);
            for (var e : cache.values()) {
                if (key(e.ticker()).equals(k) && !e.pending()) {
                    entry = e;
                    break;
                }
            }
            if (entry == null) return "";
            // Cross-style fallback with tag
            String styleTag = entry.investStyle() != null
                ? " (投资风格: " + entry.investStyle() + ")" : "";
            return formatEntry(entry, styleTag);
        }
        if (entry == null) return "";

        if (entry.pending()) {
            return "上次决策 (" + entry.date() + "): **" + entry.decision()
                + "** (置信度 " + entry.confidence() + "%) — 结果尚未揭晓\n";
        }
        return formatEntry(entry, "");
    }

    private String formatEntry(PastEntry entry, String tag) {
        return """
        **Lessons from prior decisions and outcomes:**%s
        上次分析 %s (%s): **%s** (置信度 %d%%)
        实际收益: %s | Alpha: %s | 持仓: %s
        反思: %s

        请结合上次的经验教训做出本次决策。
        """.formatted(tag, entry.ticker(), entry.date(), entry.decision(), entry.confidence(),
            entry.rawReturn(), entry.alphaReturn(), entry.holdingDays(),
            entry.reflection() != null ? entry.reflection() : "无");
    }

    /** Get past context with cross-ticker lessons. Same-ticker (up to 3) + cross-ticker (up to 3). */
    public String getPastContextFull(String ticker) {
        return getPastContextFull(ticker, null);
    }

    /** Get past context filtered by investStyle. Same-style primary, cross-style tagged. */
    public String getPastContextFull(String ticker, String investStyle) {
        var allEntries = loadAllEntries();
        if (allEntries.isEmpty()) return "";

        // Four-way split
        var sameTickerSameStyle = new ArrayList<PastEntry>();
        var sameTickerDiffStyle = new ArrayList<PastEntry>();
        var crossTickerSameStyle = new ArrayList<PastEntry>();
        var crossTickerDiffStyle = new ArrayList<PastEntry>();
        String k = key(ticker);

        for (var e : allEntries) {
            if (e.pending()) continue;
            boolean sameTicker = key(e.ticker()).equals(k);
            boolean sameStyle = investStyle != null && investStyle.equals(e.investStyle());
            if (sameTicker && sameStyle) sameTickerSameStyle.add(e);
            else if (sameTicker) sameTickerDiffStyle.add(e);
            else if (sameStyle) crossTickerSameStyle.add(e);
            else crossTickerDiffStyle.add(e);
        }

        // Reverse: most recent first
        sameTickerSameStyle.sort((a, b) -> nullSafeCmp(b.date(), a.date()));
        sameTickerDiffStyle.sort((a, b) -> nullSafeCmp(b.date(), a.date()));
        crossTickerSameStyle.sort((a, b) -> nullSafeCmp(b.date(), a.date()));
        crossTickerDiffStyle.sort((a, b) -> nullSafeCmp(b.date(), a.date()));

        StringBuilder sb = new StringBuilder();
        if (!sameTickerSameStyle.isEmpty()) {
            sb.append("**Prior analyses of ").append(ticker).append(" (same style, most recent first):**\n");
            for (int i = 0; i < Math.min(sameTickerSameStyle.size(), 3); i++)
                sb.append(formatFull(sameTickerSameStyle.get(i))).append("\n");
        }
        if (!sameTickerDiffStyle.isEmpty()) {
            sb.append("**Prior analyses of ").append(ticker).append(" (different style):**\n");
            for (int i = 0; i < Math.min(sameTickerDiffStyle.size(), 2); i++)
                sb.append(formatFullWithStyle(sameTickerDiffStyle.get(i))).append("\n");
        }
        if (!crossTickerSameStyle.isEmpty()) {
            sb.append("**Cross-ticker lessons (same style):**\n");
            for (int i = 0; i < Math.min(crossTickerSameStyle.size(), 2); i++)
                sb.append(formatReflectionOnly(crossTickerSameStyle.get(i))).append("\n");
        }
        if (!crossTickerDiffStyle.isEmpty()) {
            sb.append("**Cross-ticker lessons (different style):**\n");
            for (int i = 0; i < Math.min(crossTickerDiffStyle.size(), 1); i++)
                sb.append(formatReflectionOnly(crossTickerDiffStyle.get(i))).append("\n");
        }
        return sb.toString();
    }

    /**
     * Get the previous diagnosis report for a specific analyst role.
     * Returns formatted context with what the analyst predicted and what actually happened.
     * Analyst memory is NOT filtered by investStyle (analysts are style-agnostic).
     * Now includes invest style annotation for context.
     */
    public String getAnalystContextForPrompt(String ticker, String role) {
        // Find most recent resolved entry across all invest styles
        String k = key(ticker);
        PastEntry best = null;
        for (var e : cache.values()) {
            if (!key(e.ticker()).equals(k) || e.pending()) continue;
            if (best == null || gt(e.date(), best.date())) best = e;
        }
        if (best == null || best.reportsJson() == null) return "";

        try {
            var reports = JsonUtils.parseArray(best.reportsJson());
            if (reports == null) return "";
            for (int i = 0; i < reports.size(); i++) {
                var r = reports.getObject(i);
                if (r == null) continue;
                if (!role.equals(r.getString("role"))) continue;
                String summary = r.getString("summary");
                String sentiment = r.getString("sentiment");
                String rawRet = best.rawReturn() != null ? best.rawReturn() : "未知";
                String summaryPreview = summary != null && summary.length() > 120
                    ? summary.substring(0, 120) + "..." : summary;
                String styleNote = best.investStyle() != null
                    ? " (当时投资风格: " + best.investStyle() + ")"
                    : "";
                return String.format("""
                    【你上次的分析回顾】%s
                    上次分析 %s (%s):
                    判断: %s
                    情绪: %s
                    实际收益: %s
                    反思: %s
                    请参考上次的判断结果, 做本次分析时保持一致性或修正错误。
                    """.stripIndent(),
                    styleNote, ticker, best.date(),
                    summaryPreview != null ? summaryPreview : "无",
                    sentiment != null ? sentiment : "neutral",
                    rawRet,
                    best.reflection() != null ? best.reflection() : "无");
            }
        } catch (Exception e) {
            LOG.debug("Failed to parse analyst reports for {} {}: {}", ticker, role, e.getMessage());
        }
        return "";
    }

    /** Get the last resolved reflection for a ticker+investStyle (for self-assessment continuity). */
    public String getLastReflection(String ticker) {
        return lastReflections.get(key(ticker));
    }

    /** Get the last resolved reflection for a specific investStyle. */
    public String getLastReflection(String ticker, String investStyle) {
        return lastReflections.get(key(ticker, investStyle));
    }

    private String formatFull(PastEntry e) {
        return String.format("[%s | %s | %s | %s | %s | %s | %s]\n决策: %s\n反思: %s",
            e.date(), e.ticker(), e.investStyle() != null ? e.investStyle() : "-",
            e.decision(), e.rawReturn() != null ? e.rawReturn() : "pending",
            e.alphaReturn() != null ? e.alphaReturn() : "-",
            e.holdingDays() != null ? e.holdingDays() : "-",
            e.reasoning() != null && e.reasoning().length() > 200
                ? e.reasoning().substring(0, 200) + "..." : e.reasoning(),
            e.reflection() != null ? e.reflection() : "无");
    }

    private String formatFullWithStyle(PastEntry e) {
        String tag = e.investStyle() != null
            ? " [投资风格: " + e.investStyle() + "]"
            : "";
        return String.format("[%s | %s%s | %s | %s | %s | %s]\n决策: %s\n反思: %s",
            e.date(), e.ticker(), tag,
            e.decision(), e.rawReturn() != null ? e.rawReturn() : "pending",
            e.alphaReturn() != null ? e.alphaReturn() : "-",
            e.holdingDays() != null ? e.holdingDays() : "-",
            e.reasoning() != null && e.reasoning().length() > 200
                ? e.reasoning().substring(0, 200) + "..." : e.reasoning(),
            e.reflection() != null ? e.reflection() : "无");
    }

    private String formatReflectionOnly(PastEntry e) {
        String tag = String.format("[%s | %s | %s | %s | %s]",
            e.date(), e.ticker(), e.decision(),
            e.rawReturn() != null ? e.rawReturn() : "pending",
            e.investStyle() != null ? e.investStyle() : "-");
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

    /** List all entries for a ticker across all invest styles. */
    public List<PastEntry> listEntries(String ticker) {
        String k = key(ticker);
        return cache.values().stream()
            .filter(e -> key(e.ticker()).equals(k))
            .toList();
    }

    /** Get a single entry by ticker (returns any style match). */
    public PastEntry getEntry(String ticker) {
        return getEntry(ticker, null);
    }

    /** Get a single entry by ticker + investStyle. */
    public PastEntry getEntry(String ticker, String investStyle) {
        if (investStyle != null) {
            var e = cache.get(key(ticker, investStyle));
            if (e != null) return e;
        }
        // Fallback: any entry for this ticker
        String k = key(ticker);
        for (var e : cache.values()) {
            if (key(e.ticker()).equals(k)) return e;
        }
        return null;
    }

    /** Delete an entry by ticker. Returns true if existed and deleted. */
    public boolean deleteEntry(String ticker) {
        return deleteEntry(ticker, null);
    }

    /** Delete an entry by ticker + investStyle. */
    public boolean deleteEntry(String ticker, String investStyle) {
        String removalKey;
        PastEntry removed;
        if (investStyle != null) {
            removalKey = key(ticker, investStyle);
            removed = cache.remove(removalKey);
            if (removed != null) {
                try {
                    Files.deleteIfExists(baseDir.resolve(
                        filename(removed.ticker(), removed.investStyle())));
                } catch (IOException ignored) {}
                lastReflections.remove(removalKey);
                saveLastReflections();
            }
            return removed != null;
        } else {
            // Delete all entries for this ticker
            String k = key(ticker);
            boolean any = false;
            var iter = cache.entrySet().iterator();
            while (iter.hasNext()) {
                var e = iter.next();
                if (key(e.getValue().ticker()).equals(k)) {
                    iter.remove();
                    try {
                        Files.deleteIfExists(baseDir.resolve(
                            filename(e.getValue().ticker(), e.getValue().investStyle())));
                    } catch (IOException ignored) {}
                    lastReflections.remove(e.getKey());
                    any = true;
                }
            }
            if (any) saveLastReflections();
            return any;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Confidence calibration
    // ═══════════════════════════════════════════════════════════════

    /**
     * Compute historical accuracy statistics for a ticker from resolved entries.
     */
    public Map<String, Object> accuracyStats(String ticker) {
        return accuracyStats(ticker, null);
    }

    /** Compute accuracy stats filtered by investStyle. */
    public Map<String, Object> accuracyStats(String ticker, String investStyle) {
        String k = key(ticker);
        int wins = 0, losses = 0, total = 0, confSum = 0;
        for (var e : cache.values()) {
            if (!key(e.ticker()).equals(k) || e.pending()) continue;
            if (investStyle != null && !investStyle.equals(e.investStyle())) continue;
            total++;
            confSum += e.confidence();
            if (e.rawReturn() != null) {
                double ret = parseReturn(e.rawReturn());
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
        double calError = total > 0 ? Math.abs(rate - avgConf / 100.0) : 0;
        return Map.of(
            "wins", wins, "losses", losses, "total", total,
            "accuracyRate", String.format("%.0f%%", rate * 100),
            "avgConfidence", String.format("%.0f%%", avgConf),
            "calibrationError", String.format("%.0f%%", calError * 100));
    }

    /** Build calibration context string for PM prompt injection. */
    public String getCalibrationContext(String ticker) {
        return getCalibrationContext(ticker, null);
    }

    /** Build calibration context filtered by investStyle. */
    public String getCalibrationContext(String ticker, String investStyle) {
        var stats = accuracyStats(ticker, investStyle);
        int total = (int) stats.get("total");
        if (total == 0) return "";
        String scope = investStyle != null
            ? " (投资风格: " + investStyle + ")"
            : "";
        return String.format("""
            历史决策校准%s (积累 %d 次):
            准确率: %s | 平均置信度: %s | 校准误差: %s
            在过往 %d 次决策中, 实际区间收益为正的比例为 %s。
            请根据这一历史记录调整本次置信度, 避免过度自信或不足。
            """,
            scope, total, stats.get("accuracyRate"), stats.get("avgConfidence"),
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
                    String name = f.getFileName().toString().replace(".json", "");
                    // Parse: {TICKER}_{INVESTSTYLE}.json or legacy {TICKER}.json
                    String ticker, investStyle;
                    int lastUnderscore = name.lastIndexOf('_');
                    if (lastUnderscore > 0 && KNOWN_INVEST_STYLES.contains(name.substring(lastUnderscore + 1))) {
                        ticker = name.substring(0, lastUnderscore);
                        investStyle = name.substring(lastUnderscore + 1);
                    } else {
                        ticker = name;
                        investStyle = null; // legacy
                    }
                    String json = Files.readString(f);
                    JsonObject obj = JsonUtils.parseObject(json);
                    if (obj != null) {
                        // Prefer parsed investStyle, fall back to filename-derived
                        String parsedStyle = obj.getString("investStyle");
                        if (parsedStyle == null || parsedStyle.isBlank())
                            parsedStyle = investStyle;
                        cache.put(key(ticker, parsedStyle), new PastEntry(
                            ticker,
                            parsedStyle,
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
            m.put("ticker", entry.ticker());
            m.put("investStyle", entry.investStyle());
            m.put("market", entry.market());
            m.put("date", entry.date());
            m.put("decision", entry.decision()); m.put("confidence", entry.confidence());
            m.put("position", entry.position()); m.put("reasoning", entry.reasoning());
            m.put("pending", entry.pending());
            if (entry.rawReturn() != null) m.put("rawReturn", entry.rawReturn());
            if (entry.alphaReturn() != null) m.put("alphaReturn", entry.alphaReturn());
            if (entry.holdingDays() != null) m.put("holdingDays", entry.holdingDays());
            if (entry.reflection() != null) m.put("reflection", entry.reflection());
            if (entry.reportsJson() != null) m.put("reports", entry.reportsJson());
            Files.writeString(baseDir.resolve(filename(entry.ticker(), entry.investStyle())),
                JsonUtils.stringify(m));
        } catch (IOException e) {
            LOG.warn("Failed to save memory for {}", ticker, e);
        }
    }

    /** Persist lastReflections to disk so continuity survives restarts. */
    private void saveLastReflections() {
        try {
            var copy = new LinkedHashMap<String, Object>();
            for (var e : lastReflections.entrySet()) {
                copy.put(e.getKey(), e.getValue());
            }
            Files.writeString(lastReflectionsFile(), JsonUtils.stringify(copy));
        } catch (IOException e) {
            LOG.warn("Failed to persist lastReflections: {}", e.getMessage());
        }
    }

    /** Load lastReflections from disk. Silently handles missing/corrupt file. */
    private void loadLastReflections() {
        Path f = lastReflectionsFile();
        if (!Files.exists(f)) return;
        try {
            JsonObject obj = JsonUtils.parseObject(Files.readString(f));
            if (obj != null) {
                for (String key : obj.keySet()) {
                    String val = obj.getString(key);
                    if (val != null) {
                        lastReflections.put(key, val);
                    }
                }
                LOG.info("Loaded {} lastReflections entries from disk", lastReflections.size());
            }
        } catch (Exception e) {
            LOG.warn("Failed to load lastReflections: {}", e.getMessage());
        }
    }

    /** Null-safe string comparison for dates. */
    private static int nullSafeCmp(String a, String b) {
        if (a == null && b == null) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        return a.compareTo(b);
    }

    /** Null-safe greater-than for strings. */
    private static boolean gt(String a, String b) {
        return nullSafeCmp(a, b) > 0;
    }

    /**
     * Migrate legacy {TICKER}.json files to {TICKER}_value.json.
     * Runs once at startup after loadAll().
     */
    private void migrateLegacyFiles() {
        try (var files = Files.list(baseDir)) {
            files.filter(f -> f.toString().endsWith(".json")).forEach(f -> {
                String name = f.getFileName().toString().replace(".json", "");
                // Only migrate files without an underscore-philosophy suffix
                int lastUnderscore = name.lastIndexOf('_');
                if (lastUnderscore > 0 && KNOWN_INVEST_STYLES.contains(name.substring(lastUnderscore + 1)))
                    return; // Already migrated
                try {
                    String json = Files.readString(f);
                    JsonObject obj = JsonUtils.parseObject(json);
                    if (obj != null && (obj.getString("investStyle") == null || obj.getString("investStyle").isBlank())) {
                        obj.put("investStyle", "value");
                        String newName = name + "_value.json";
                        Files.writeString(baseDir.resolve(newName), JsonUtils.stringify(obj));
                        Files.delete(f);
                        LOG.info("Migrated legacy memory file: {} → {}", name + ".json", newName);
                    }
                } catch (Exception e) {
                    LOG.warn("Failed to migrate legacy memory file {}: {}", name, e.getMessage());
                }
            });
        } catch (IOException ignored) {}
    }
}
