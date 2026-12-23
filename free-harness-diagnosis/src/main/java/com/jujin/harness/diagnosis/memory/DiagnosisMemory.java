package com.jujin.harness.diagnosis.memory;
import com.jujin.harness.diagnosis.role.RoleCatalog;

import com.jujin.harness.diagnosis.role.Analyst;
import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Symbol;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
 *
 * <p>边界（2026-11-07）：本类是 per-ticker 诊股复盘（Phase A/B 延迟反思），
 * 与 agent 长期记忆 data/memory/MemoryStore、对话原始流 ChatSessionStore
 * 是三套独立系统，互不复用。
 */
public final class DiagnosisMemory {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisMemory.class);
    private final int maxEntries;
    final Path baseDir;   // package-visible for MemoryFileIO
    final Map<String, PastEntry> cache = new ConcurrentHashMap<>();   // shared with MemoryFileIO
    final Map<String, String> lastReflections = new ConcurrentHashMap<>();   // shared with MemoryFileIO
    private final MemoryFileIO io;
    /** 被新决策覆盖的已复盘条目另行归档；否则 accuracyStats 只能看到每票每风格最新一条。 */
    private final java.util.List<PastEntry> calibrationHistory = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.nio.file.Path calibrationHistoryFile;

    public record PastEntry(
        String ticker, String investStyle, String market, String date, String decision,
        int confidence, int position, String reasoning,
        boolean pending, String rawReturn, String alphaReturn, String holdingDays,
        String reflection, String reportsJson
    ) {}

    /** Outcome of a resolved decision. */
    public record Outcome(double rawReturn, Double alphaReturn, int holdingDays, String reflection) {}

    public DiagnosisMemory(@Symbol("${MEMORY_MAX_ENTRIES:50}") int maxEntries) {
        this.maxEntries = maxEntries;
        // 2026-11-07 layout：诊断域单一真源 = dataRoot/diagnosis（原 store/diagnosis 已迁移）
        this.baseDir = com.jujin.harness.kernel.DataLayout.diagnosisDir().resolve("memory");
        try { Files.createDirectories(this.baseDir); } catch (IOException ignored) {}
        this.io = new MemoryFileIO(this.baseDir, this.cache, this.lastReflections);
        this.calibrationHistoryFile = this.baseDir.resolve("calibration-history.jsonl");
        io.loadAll();
        io.loadLastReflections();
        loadCalibrationHistory();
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
                reportsJson = JsonUtils.toJson(list);
            } catch (Exception e) {
                LOG.debug("Failed to serialize analyst reports: {}", e.getMessage());
            }
        }
        // Snapshot previous resolved reflection before overwriting (for self-assessment)
        var old = cache.get(MemoryFileIO.key(ticker, investStyle));
        if (old != null && !old.pending()) {
            archiveResolved(old);   // 覆盖前归档，校准统计不能只剩最新一条
            if (old.reflection() != null) {
                lastReflections.put(MemoryFileIO.key(ticker, investStyle), old.reflection());
                io.saveLastReflections();
            }
        }

        var entry = new PastEntry(
            ticker, investStyle, market != null ? market.name() : "CN", result.date(), result.decision().name(),
            result.confidence() != null ? result.confidence().intValue() : 0,
            result.position() != null ? result.position().intValue() : 0,
            result.reasoning(),
            true, null, null, null, null, reportsJson
        );
        cache.put(MemoryFileIO.key(ticker, investStyle), entry);
        io.save(ticker, entry);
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
            var k = MemoryFileIO.key(e.ticker(), e.investStyle());
            cache.remove(k);
            lastReflections.remove(k);   // 副表同步淘汰 — 旧实现单调增长（审计 F-14）
            io.deleteFile(e.ticker(), e.investStyle());
        }
        if (toDrop > 0) io.saveLastReflections();
        LOG.info("Memory rotation: dropped {} oldest entries, {} remain", toDrop, cache.size());
    }

    // ═══════════════════════════════════════════════════════════════
    // Phase B: Resolve (called before next diagnosis)
    // ═══════════════════════════════════════════════════════════════

    /** Get pending entries that need resolution (searches all invest styles). */
    public Optional<PastEntry> getPending(String ticker) {
        String k = MemoryFileIO.key(ticker);
        for (var e : cache.values()) {
            if (MemoryFileIO.key(e.ticker()).equals(k) && e.pending()) {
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
        var old = cache.get(MemoryFileIO.key(ticker, investStyle));
        if (old == null || !old.pending()) return;
        String rawFmt = String.format("%+.1f%%", outcome.rawReturn() * 100);
        String alphaFmt = outcome.alphaReturn() != null
            ? String.format("%+.1f%%", outcome.alphaReturn() * 100) : "N/A";
        var resolved = new PastEntry(
            old.ticker(), investStyle, old.market(), old.date(), old.decision(),
            old.confidence(), old.position(), old.reasoning(),
            false, rawFmt, alphaFmt, outcome.holdingDays() + "d",
            outcome.reflection(), old.reportsJson()
        );
        cache.put(MemoryFileIO.key(ticker, investStyle), resolved);
        io.save(ticker, resolved);
        // Also snapshot for self-assessment continuity
        if (outcome.reflection() != null) {
            lastReflections.put(MemoryFileIO.key(ticker, investStyle), outcome.reflection());
            io.saveLastReflections();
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
        var entry = cache.get(MemoryFileIO.key(ticker, investStyle));
        if (entry == null && investStyle != null) {
            // Fallback: check any entry for this ticker
            String k = MemoryFileIO.key(ticker);
            for (var e : cache.values()) {
                if (MemoryFileIO.key(e.ticker()).equals(k) && !e.pending()) {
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
        String k = MemoryFileIO.key(ticker);

        for (var e : allEntries) {
            if (e.pending()) continue;
            boolean sameTicker = MemoryFileIO.key(e.ticker()).equals(k);
            boolean sameStyle = investStyle != null && investStyle.equals(e.investStyle());
            if (sameTicker && sameStyle) sameTickerSameStyle.add(e);
            else if (sameTicker) sameTickerDiffStyle.add(e);
            else if (sameStyle) crossTickerSameStyle.add(e);
            else crossTickerDiffStyle.add(e);
        }

        // Reverse: most recent first
        sameTickerSameStyle.sort((a, b) -> cmpDateDesc(b.date(), a.date()));
        sameTickerDiffStyle.sort((a, b) -> cmpDateDesc(b.date(), a.date()));
        crossTickerSameStyle.sort((a, b) -> cmpDateDesc(b.date(), a.date()));
        crossTickerDiffStyle.sort((a, b) -> cmpDateDesc(b.date(), a.date()));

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
        String k = MemoryFileIO.key(ticker);
        PastEntry best = null;
        for (var e : cache.values()) {
            if (!MemoryFileIO.key(e.ticker()).equals(k) || e.pending()) continue;
            if (best == null || cmpDateDesc(e.date(), best.date()) > 0) best = e;
        }
        if (best == null || best.reportsJson() == null) return "";

        try {
            var reports = JsonUtils.parseArray(best.reportsJson());
            if (reports == null) return "";
            for (int i = 0; i < reports.size(); i++) {
                var r = reports.getObject(i);
                if (r == null) continue;
                // 历史兼容（2026-11-17 设计）：reports.role 可能来自三代旧形态
                // （role_market / market / analyst-market）——统一经 RoleCatalog 别名表归一
                if (!role.equals(com.jujin.harness.diagnosis.role.RoleCatalog.normalizeLegacy(
                        r.getString("role")))) continue;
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
        return lastReflections.get(MemoryFileIO.key(ticker));
    }

    /** Get the last resolved reflection for a specific investStyle. */
    public String getLastReflection(String ticker, String investStyle) {
        return lastReflections.get(MemoryFileIO.key(ticker, investStyle));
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
        String k = MemoryFileIO.key(ticker);
        return cache.values().stream()
            .filter(e -> MemoryFileIO.key(e.ticker()).equals(k))
            .toList();
    }

    /** Get a single entry by ticker (returns any style match). */
    public PastEntry getEntry(String ticker) {
        return getEntry(ticker, null);
    }

    /** Get a single entry by ticker + investStyle. */
    public PastEntry getEntry(String ticker, String investStyle) {
        if (investStyle != null) {
            var e = cache.get(MemoryFileIO.key(ticker, investStyle));
            if (e != null) return e;
        }
        // Fallback: any entry for this ticker
        String k = MemoryFileIO.key(ticker);
        for (var e : cache.values()) {
            if (MemoryFileIO.key(e.ticker()).equals(k)) return e;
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
            removalKey = MemoryFileIO.key(ticker, investStyle);
            removed = cache.remove(removalKey);
            if (removed != null) {
                io.deleteFile(removed.ticker(), removed.investStyle());
                lastReflections.remove(removalKey);
                io.saveLastReflections();
            }
            return removed != null;
        } else {
            // Delete all entries for this ticker
            String k = MemoryFileIO.key(ticker);
            boolean any = false;
            var iter = cache.entrySet().iterator();
            while (iter.hasNext()) {
                var e = iter.next();
                if (MemoryFileIO.key(e.getValue().ticker()).equals(k)) {
                    iter.remove();
                    io.deleteFile(e.getValue().ticker(), e.getValue().investStyle());
                    lastReflections.remove(e.getKey());
                    any = true;
                }
            }
            if (any) io.saveLastReflections();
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

    private void loadCalibrationHistory() {
        try {
            if (!Files.isRegularFile(calibrationHistoryFile)) return;
            for (String line : Files.readAllLines(calibrationHistoryFile, java.nio.charset.StandardCharsets.UTF_8)) {
                var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(line);
                if (o == null) continue;
                var m = o.toMap();
                calibrationHistory.add(new PastEntry(
                    str(m.get("ticker")), str(m.get("investStyle")), str(m.get("market")),
                    str(m.get("date")), str(m.get("decision")),
                    intOf(m.get("confidence")), intOf(m.get("position")), str(m.get("reasoning")),
                    false, str(m.get("rawReturn")), str(m.get("alphaReturn")),
                    str(m.get("holdingDays")), str(m.get("reflection")), str(m.get("reportsJson"))));
            }
        } catch (Exception e) {
            LOG.warn("calibration history load failed: {}", e.getMessage());
        }
    }

    private synchronized void archiveResolved(PastEntry e) {
        calibrationHistory.add(e);
        try {
            var m = new LinkedHashMap<String, Object>();
            m.put("ticker", e.ticker()); m.put("investStyle", e.investStyle());
            m.put("market", e.market()); m.put("date", e.date()); m.put("decision", e.decision());
            m.put("confidence", e.confidence()); m.put("position", e.position());
            m.put("reasoning", e.reasoning()); m.put("rawReturn", e.rawReturn());
            m.put("alphaReturn", e.alphaReturn()); m.put("holdingDays", e.holdingDays());
            m.put("reflection", e.reflection()); m.put("reportsJson", e.reportsJson());
            Files.writeString(calibrationHistoryFile,
                com.jujin.freeway.commons.json.JsonUtils.toJson(m) + "\n",
                java.nio.charset.StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
        } catch (Exception ex) {
            LOG.warn("calibration history append failed: {}", ex.getMessage());
        }
    }

    private static String str(Object v) { return v == null ? null : String.valueOf(v); }
    private static int intOf(Object v) {
        if (v instanceof Number n) return n.intValue();
        try { return v == null ? 0 : Integer.parseInt(String.valueOf(v)); }
        catch (NumberFormatException e) { return 0; }
    }

    /**
     * De-duplicated resolved entries across the current cache and archived calibration history.
     * Dedupe key matches {@link #accuracyStats}: ticker/style/date/decision/rawReturn.
     */
    public List<PastEntry> resolvedLedgerEntries() {
        var seen = new java.util.HashSet<String>();
        var entries = new java.util.ArrayList<PastEntry>();
        var all = new java.util.ArrayList<PastEntry>(cache.values());
        all.addAll(calibrationHistory);
        for (var e : all) {
            if (e.pending()) continue;
            String dedupe = e.ticker() + "|" + e.investStyle() + "|" + e.date() + "|"
                + e.decision() + "|" + e.rawReturn();
            if (seen.add(dedupe)) entries.add(e);
        }
        entries.sort(java.util.Comparator.comparing((PastEntry e) -> e.date() == null ? "" : e.date()).reversed());
        return entries;
    }

    /** Global diagnosis outcome/calibration ledger (no LLM; descriptive only). */
    public Map<String, Object> calibrationLedger() { return calibrationLedger(100); }

    public Map<String, Object> calibrationLedger(int limit) {
        var entries = resolvedLedgerEntries();
        var out = ledgerStats(entries);
        out.put("schemaVersion", "diagnosis-calibration-v1");
        out.put("generatedAt", java.time.Instant.now().toString());
        var byStyle = new java.util.TreeMap<String, Map<String, Object>>();
        var groups = new java.util.LinkedHashMap<String, List<PastEntry>>();
        for (var e : entries) {
            String style = e.investStyle() == null || e.investStyle().isBlank() ? "unknown" : e.investStyle();
            groups.computeIfAbsent(style, k -> new java.util.ArrayList<>()).add(e);
        }
        for (var e : groups.entrySet()) byStyle.put(e.getKey(), ledgerStats(e.getValue()));
        out.put("byStyle", byStyle);
        out.put("confidenceBuckets", ledgerBuckets(entries));
        out.put("pendingCount", cache.values().stream().filter(PastEntry::pending).count());
        int n = Math.max(0, Math.min(500, limit));
        var recent = new java.util.ArrayList<Map<String, Object>>();
        for (var e : entries) {
            if (recent.size() >= n) break;
            var m = new java.util.LinkedHashMap<String, Object>();
            m.put("ticker", e.ticker()); m.put("investStyle", e.investStyle());
            m.put("date", e.date()); m.put("decision", e.decision());
            m.put("confidence", e.confidence()); m.put("position", e.position());
            m.put("rawReturn", e.rawReturn()); m.put("alphaReturn", e.alphaReturn());
            m.put("holdingDays", e.holdingDays()); m.put("directionHit", directionHit(e));
            m.put("reflection", e.reflection());
            recent.add(m);
        }
        out.put("recentOutcomes", recent);
        out.put("caveats", List.of(
            "仅统计已 resolve 的诊断；样本非随机，存在幸存者/选择偏差",
            "holdingDays 随复盘时点而变，不是固定 horizon 的前瞻收益",
            "HOLD 不计入方向胜负；accuracy 为 BUY/SELL 方向命中率",
            "brierScore 使用 confidence/100 作为所报方向命中概率；仅方向样本"));
        return out;
    }

    private static Boolean directionHit(PastEntry e) {
        if (e.rawReturn() == null) return null;
        boolean buy = "BUY".equals(e.decision()) || "OVERWEIGHT".equals(e.decision());
        boolean sell = "SELL".equals(e.decision()) || "UNDERWEIGHT".equals(e.decision());
        if (!buy && !sell) return null;
        double ret = parseReturn(e.rawReturn());
        return (buy && ret > 0) || (sell && ret < 0);
    }

    private static Map<String, Object> ledgerStats(List<PastEntry> entries) {
        int wins = 0, losses = 0, directional = 0, valid = 0, positive = 0, hold = 0;
        double confSum = 0, brier = 0;
        for (var e : entries) {
            if (e.rawReturn() == null) continue;
            double ret = parseReturn(e.rawReturn());
            valid++;
            if (ret > 0) positive++;
            boolean buy = "BUY".equals(e.decision()) || "OVERWEIGHT".equals(e.decision());
            boolean sell = "SELL".equals(e.decision()) || "UNDERWEIGHT".equals(e.decision());
            if (buy || sell) {
                directional++;
                confSum += e.confidence();
                boolean hit = (buy && ret > 0) || (sell && ret < 0);
                if (hit) wins++; else losses++;
                double p = Math.max(0, Math.min(1, e.confidence() / 100.0));
                brier += (p - (hit ? 1.0 : 0.0)) * (p - (hit ? 1.0 : 0.0));
            } else if ("HOLD".equals(e.decision())) hold++;
        }
        double rate = directional > 0 ? (double) wins / directional : 0;
        double avgConf = directional > 0 ? confSum / directional : 0;
        var out = new java.util.LinkedHashMap<String, Object>();
        out.put("sampleSize", entries.size());
        out.put("validReturns", valid);
        out.put("directional", directional);
        out.put("wins", wins); out.put("losses", losses); out.put("holdCount", hold);
        out.put("positiveReturns", positive);
        out.put("accuracy", directional > 0 ? round4(rate) : null);
        out.put("positiveRate", valid > 0 ? round4((double) positive / valid) : null);
        out.put("avgConfidence", directional > 0 ? round4(avgConf) : null);
        out.put("calibrationError", directional > 0 ? round4(Math.abs(rate - avgConf / 100.0)) : null);
        out.put("brierScore", directional > 0 ? round4(brier / directional) : null);
        return out;
    }

    private static List<Map<String, Object>> ledgerBuckets(List<PastEntry> entries) {
        String[] labels = {"<50", "50-59", "60-69", "70-79", "80-89", "90-100"};
        int[] n = new int[labels.length], w = new int[labels.length];
        double[] cs = new double[labels.length];
        for (var e : entries) {
            if (e.rawReturn() == null) continue;
            boolean buy = "BUY".equals(e.decision()) || "OVERWEIGHT".equals(e.decision());
            boolean sell = "SELL".equals(e.decision()) || "UNDERWEIGHT".equals(e.decision());
            if (!buy && !sell) continue;
            int c = Math.max(0, Math.min(100, e.confidence()));
            int b = c < 50 ? 0 : c < 60 ? 1 : c < 70 ? 2 : c < 80 ? 3 : c < 90 ? 4 : 5;
            n[b]++; cs[b] += c;
            double ret = parseReturn(e.rawReturn());
            if ((buy && ret > 0) || (sell && ret < 0)) w[b]++;
        }
        var out = new java.util.ArrayList<Map<String, Object>>();
        for (int i = 0; i < labels.length; i++) {
            if (n[i] == 0) continue;
            var m = new java.util.LinkedHashMap<String, Object>();
            m.put("bucket", labels[i]); m.put("samples", n[i]); m.put("wins", w[i]);
            m.put("losses", n[i] - w[i]);
            double acc = (double) w[i] / n[i];
            m.put("accuracy", round4(acc));
            m.put("avgConfidence", round4(cs[i] / n[i]));
            m.put("calibrationError", round4(Math.abs(acc - (cs[i] / n[i]) / 100.0)));
            out.add(m);
        }
        return out;
    }

    private static double round4(double v) { return Math.round(v * 10000.0) / 10000.0; }

    /** Compute accuracy stats filtered by investStyle. */
    public Map<String, Object> accuracyStats(String ticker, String investStyle) {
        String k = MemoryFileIO.key(ticker);
        int wins = 0, losses = 0, directionalTotal = 0;
        int resolved = 0, positive = 0, validReturns = 0, hold = 0, confSum = 0;
        var seen = new java.util.HashSet<String>();
        var entries = new java.util.ArrayList<PastEntry>(cache.values());
        entries.addAll(calibrationHistory);
        for (var e : entries) {
            if (!MemoryFileIO.key(e.ticker()).equals(k) || e.pending()) continue;
            // 同一 ticker/style/date/decision 只计一次（归档与当前缓存可能短暂重叠）
            String dedupe = e.ticker() + "|" + e.investStyle() + "|" + e.date() + "|"
                + e.decision() + "|" + e.rawReturn();
            if (!seen.add(dedupe)) continue;
            resolved++;
            if (e.rawReturn() != null) {
                double ret = parseReturn(e.rawReturn());
                validReturns++;
                if (ret > 0) positive++;
                boolean isBuy = "BUY".equals(e.decision()) || "OVERWEIGHT".equals(e.decision());
                boolean isSell = "SELL".equals(e.decision()) || "UNDERWEIGHT".equals(e.decision());
                if (isBuy || isSell) {
                    directionalTotal++;
                    confSum += e.confidence();
                    if ((isBuy && ret > 0) || (isSell && ret < 0)) wins++;
                    else losses++;
                } else if ("HOLD".equals(e.decision())) {
                    hold++;   // HOLD 没有方向胜负，不能无条件算胜
                }
            }
        }
        double rate = directionalTotal > 0 ? (double) wins / directionalTotal : 0;
        double avgConf = directionalTotal > 0 ? (double) confSum / directionalTotal : 0;
        double calError = directionalTotal > 0 ? Math.abs(rate - avgConf / 100.0) : 0;
        double positiveRate = validReturns > 0 ? (double) positive / validReturns : 0;
        var out = new LinkedHashMap<String, Object>();
        out.put("wins", wins); out.put("losses", losses); out.put("total", resolved);
        out.put("directionalTotal", directionalTotal); out.put("holdCount", hold);
        out.put("validReturns", validReturns); out.put("positiveReturns", positive);
        out.put("accuracyRate", directionalTotal > 0 ? String.format("%.0f%%", rate * 100) : "N/A");
        out.put("positiveRate", validReturns > 0 ? String.format("%.0f%%", positiveRate * 100) : "N/A");
        out.put("avgConfidence", directionalTotal > 0 ? String.format("%.0f%%", avgConf) : "N/A");
        out.put("calibrationError", directionalTotal > 0 ? String.format("%.0f%%", calError * 100) : "N/A");
        return out;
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
            历史决策校准%s (累计 %d 次已复盘样本):
            方向判断: %d 胜 / %d 负，准确率 %s（仅 BUY/SELL 方向；HOLD %d 次不计方向胜负）
            实际区间收益为正的比例: %s（%d/%d 个有效收益样本）
            平均置信度: %s | 方向校准误差: %s
            请根据这一历史记录调整本次置信度，避免过度自信或不足。
            """,
            scope, total, stats.get("wins"), stats.get("losses"),
            stats.get("accuracyRate"), stats.get("holdCount"),
            stats.get("positiveRate"), stats.get("positiveReturns"), stats.get("validReturns"),
            stats.get("avgConfidence"), stats.get("calibrationError"));
    }

    /** Null-safe descending date comparator for sort(). */
    private static int cmpDateDesc(String a, String b) {
        if (a == b) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        return a.compareTo(b);
    }

    private static double parseReturn(String raw) {
        if (raw == null || raw.isBlank()) return 0;
        try {
            return Double.parseDouble(raw.replace("%", "").replace("+", ""));
        } catch (NumberFormatException e) { return 0; }
    }

}
