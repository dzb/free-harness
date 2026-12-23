package com.jujin.harness.diagnosis.store;

import com.jujin.harness.diagnosis.role.Analyst;
import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.TimeUtils;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.format.DateTimeFormatter;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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
public final class JsonlDiagnosisStore {

    private static final Logger LOG = LoggerFactory.getLogger(JsonlDiagnosisStore.class);

    private final Path baseDir;
    private final Path historyDir;
    private final Path indexDir;
    private final DiagnosisSearchIndex searchIndex;

    /** 生产构造：诊断域 = DataLayout.diagnosisDir()（dataRoot/diagnosis，单一真源）。 */
    @Inject
    public JsonlDiagnosisStore(@Inject DiagnosisSearchIndex searchIndex) {
        this(com.jujin.harness.kernel.DataLayout.diagnosisDir(), searchIndex);
    }

    /** 诊断目录直指构造（迁移/工具用）。 */
    public JsonlDiagnosisStore(Path diagnosisDir, DiagnosisSearchIndex searchIndex) {
        this.baseDir = diagnosisDir;
        this.historyDir = this.baseDir.resolve("history");
        this.indexDir = this.baseDir.resolve("index");
        this.searchIndex = searchIndex;
        try {
            Files.createDirectories(historyDir);
            Files.createDirectories(indexDir);
        } catch (IOException e) {
            LOG.error("Failed to create diagnosis directories", e);
        }
    }

    /** 测试用便捷构造（无 FTS 索引；入参语义 = 旧版上级目录）。 */
    public JsonlDiagnosisStore(Path baseDir) {
        this(baseDir.resolve("store/diagnosis"), null);
    }

    // ═══════════════════════════════════════════════════════════════
    // Path helpers
    // ═══════════════════════════════════════════════════════════════

    /** 文件名片段白名单：拒绝可穿越目录的 code/style 输入（审计 2026-09，B2/B3）。 */
    private static boolean safeComponent(String s) {
        return s != null && s.matches("[A-Za-z0-9._\\-]{1,64}");
    }

    private Path historyFile(Market market, String code) {
        if (!safeComponent(code)) {
            LOG.warn("DiagnosisStore rejected unsafe code component: {}", code);
            return null;
        }
        return historyDir.resolve(market.name() + "_" + code + ".jsonl");
    }

    private Path indexFile(Market market, String investStyle) {
        String style = canonicalStyle(investStyle);
        return indexDir.resolve(market.name() + "_" + style + ".jsonl");
    }

    /** 风格 id 规范化 — 未知/原始值收敛到 canonical id，写读两侧一致，路径可预测。 */
    private static String canonicalStyle(String investStyle) {
        return com.jujin.harness.diagnosis.InvestStyleProfile.of(investStyle).id();
    }

    // ═══════════════════════════════════════════════════════════════
    // Save
    // ═══════════════════════════════════════════════════════════════

    /** Save diagnosis result with investStyle and optional fingerprint. */
    public void save(DiagnosisResult result, Market market, String investStyle, String fingerprint) {
        String style = canonicalStyle(investStyle);
        String code = result.ticker();

        // Skip if last history entry for this stock has the same date+style+fingerprint
        // (duplicate guard). 审计修复 2026-09：旧实现只比 date+style 就跳过，盘后数据
        // 更新触发的重跑（新指纹）结果被静默丢弃 → 当日每个请求都全价重跑且新结果永不落盘。
        Path histFile = historyFile(market, code);
        if (histFile == null) return;
        if (lastHistoryEntryMatches(histFile, code, result.date(), style, fingerprint,
                result.orchestration())) {
            return;
        }

        // 1. Per-stock history entry (full) — 真源，写失败上抛（审计 2026-11-18 P1-3：
        //    静默吞掉会让 history 与派生索引分叉，调用方拿不到"账本缺行"信号）
        // 一条决策修订的稳定标识：同票同日不同风格/更正必须能在索引里区分。
        String revision = java.util.UUID.randomUUID().toString();
        var full = serializeFull(result, style, fingerprint, revision);
        appendLine(histFile, JsonUtils.toJson(full), true);

        // 2. Style index entry (minimal) — 派生，失败只记日志
        var idx = serializeIndex(result, style, fingerprint, revision);
        appendLine(indexFile(market, style), JsonUtils.toJson(idx), false);

        // 3. FTS 派生索引写穿透（cindy 纪律：索引失败不阻塞主路径）
        if (searchIndex != null) searchIndex.index(full);
    }

    /**
     * Check if the last entry in the history file matches the given code+date+style.
     * Prevents duplicate entries from repeated diagnoses on the same day for the same stock.
     * When both sides carry a fingerprint, a stale-fp last entry means the data/logic
     * changed since — the new (fresher) result must be appended, not swallowed.
     */
    private boolean lastHistoryEntryMatches(Path file, String code, String date, String style,
                                            String newFingerprint, String orchestration) {
        if (!Files.exists(file)) return false;
        try {
            var lines = Files.readAllLines(file, StandardCharsets.UTF_8);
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
                // 失败条目不是"有效旧结论"：同一指纹的重跑成功必须能落盘，
                // 否则失败会永远卡住当日账本（P0-1）。
                if (isFailedJson(obj)) return false;
                // 执行策略不同的记录互不去重（2026-11-16：PM loop 无指纹，
                // 曾被当成"重复"吞掉，导致 quick 结果永不落盘）
                // 历史记录无 orchestration 字段 = DAG（该字段 2026-11-16 才加）
                String oldOrch = obj.getString("orchestration");
                if (oldOrch == null) oldOrch = "dag";
                String newOrch = orchestration != null ? orchestration : "dag";
                if (!oldOrch.equals(newOrch)) return false;
                String oldFp = obj.getString("_fingerprint");
                if (newFingerprint == null || oldFp == null) return true; // 无 DAG 信息可比 → 维持旧去重语义
                return newFingerprint.equals(oldFp);
            }
        } catch (IOException e) {
            // 轮次 3 修复 M4：读失败此前静默返回 false → 当日重复条目无告警堆积；
            // 保守判"已存在"（宁可不写，fp 校验失败比重复堆积可探测）
            LOG.warn("fingerprint read failed for {} — conservatively treating as duplicate: {}",
                code, e.getMessage());
            return true;
        }
        // 文件不存在 / 解析为 null / 无 JSON 内容 → 无可比对条目，允许写入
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

    /**
     * 追加一行。
     *
     * @param isSourceOfTruth true = history 账本（真源）——写失败上抛，绝不静默；
     *                        false = index（派生）——失败记日志不阻塞主路径。
     */
    private void appendLine(Path file, String line, boolean isSourceOfTruth) {
        try {
            Files.writeString(file, line + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            if (isSourceOfTruth)
                throw new IllegalStateException("诊断账本写入失败: " + file.getFileName(), e);
            LOG.error("Failed to append to {}: {}", file.getFileName(), e.getMessage());
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // Serialization
    // ═══════════════════════════════════════════════════════════════

    /** Full serialization for history files — includes reasoning. */
    private Map<String, Object> serializeFull(DiagnosisResult r, String investStyle,
                                              String fingerprint, String revision) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", r.ticker());
        m.put("name", r.tickerName() != null ? r.tickerName() : "");
        m.put("date", r.date());
        m.put("decision", r.decision().name());
        m.put("confidence", r.confidence() != null ? r.confidence().intValue() : 0);
        m.put("position", r.position() != null ? r.position().intValue() : 0);
        m.put("reasoning", r.reasoning() != null ? r.reasoning() : "");
        // Full report bodies — persisted so history can restore the whole report,
        // not just the headline decision.
        m.put("investmentPlan", r.investmentPlan() != null ? r.investmentPlan() : "");
        m.put("tradingPlan", r.tradingPlan() != null ? r.tradingPlan() : "");
        m.put("riskDebateSummary", r.riskDebateSummary() != null ? r.riskDebateSummary() : "");
        m.put("debateSummary", r.debateSummary() != null ? r.debateSummary() : "");
        // PM decision detail
        m.put("keyFactor", r.keyFactor() != null ? r.keyFactor() : "");
        m.put("dissentRuling", r.dissentRuling() != null ? r.dissentRuling() : "");
        m.put("invalidation", r.invalidation() != null ? r.invalidation() : "");
        m.put("confidenceBasis", r.confidenceBasis() != null ? r.confidenceBasis() : "");
        m.put("assumptions", r.assumptions() != null ? r.assumptions() : "");
        m.put("orchestration", r.orchestration() != null ? r.orchestration() : "dag");
        var si = r.stockInfo();
        if (si != null) {
            m.put("industry", si.industry() != null ? si.industry() : "");
            m.put("board", si.board() != null ? si.board().label() : "");
            m.put("area", si.area() != null ? si.area() : "");
            m.put("conceptTags", si.conceptTags() != null ? String.join(", ", si.conceptTags()) : "");
        }
        m.put("investStyle", investStyle);
        m.put("_revision", revision);
        m.put("timestamp", Instant.now().toString());
        if (r.failedNodes() != null && !r.failedNodes().isEmpty()) {
            m.put("failedNodes", String.join(",", r.failedNodes()));
        }
        m.put("degraded", r.degraded() ? "true" : "false");
        m.put("status", r.isFailed() ? "failed" : "ok");
        if (r.evidencePack() != null) m.put("evidencePack", r.evidencePack().toJsonString());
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
            m.put("analystReports", JsonUtils.toJson(reports));
        }
        return m;
    }

    /** Minimal serialization for index files — key decision fields only. */
    private Map<String, Object> serializeIndex(DiagnosisResult r, String investStyle,
                                               String fingerprint, String revision) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", r.ticker());
        m.put("name", r.tickerName() != null ? r.tickerName() : "");
        m.put("date", r.date());
        m.put("decision", r.decision().name());
        m.put("confidence", r.confidence() != null ? r.confidence().intValue() : 0);
        m.put("position", r.position() != null ? r.position().intValue() : 0);
        m.put("reasoning", r.reasoning() != null ? r.reasoning() : "");
        m.put("investStyle", investStyle);
        m.put("_revision", revision);
        m.put("timestamp", Instant.now().toString());
        if (r.failedNodes() != null && !r.failedNodes().isEmpty()) {
            m.put("failedNodes", String.join(",", r.failedNodes()));
        }
        m.put("degraded", r.degraded() ? "true" : "false");
        m.put("status", r.isFailed() ? "failed" : "ok");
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
        // Full report bodies + classification metadata (absent on legacy entries)
        for (String k : new String[]{"investmentPlan", "tradingPlan", "riskDebateSummary",
                                      "debateSummary", "industry", "board", "area",
                                      "conceptTags", "analystReports",
                                      "keyFactor", "dissentRuling", "invalidation",
                                      "confidenceBasis", "assumptions", "failedNodes", "degraded",
                                      "status", "orchestration", "evidencePack"}) {
            String v = obj.getString(k);
            if (v != null && !v.isBlank()) m.put(k, v);
        }
        m.put("investStyle", obj.getString("investStyle"));
        m.put("_revision", obj.getString("_revision"));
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
        if (file == null || !Files.exists(file)) return List.of();
        try {
            var lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            // Validate each line is parseable JSON; log corruption once per file
            boolean warned = false;
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i).strip();
                if (line.isBlank()) continue;
                if (!line.startsWith("{")) {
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

    // ═══════════════════════════════════════════════════════════════
    // Query: per-stock (from history)
    // ═══════════════════════════════════════════════════════════════

    /**
     * 读取范围（审计 2026-11-18-R2 A2）——把"要不要包含 quick"从各 handler 的手写
     * filter 提升为显式契约。产品语义：quick 落账但**不冒充正式记录**，所以正式读取
     * （/latest、get_latest_diagnosis、批量/复盘）默认 {@link #FORMAL}；只有用户显式
     * 查历史时才允许 {@link #ALL}，且响应保留 {@code orchestration} 供 UI 标记。
     */
    public enum DiagnosisScope {
        /** 只认正式 DAG 条目（排除 orchestration=pm-loop）。 */
        FORMAL,
        /** 全部条目（含 quick），调用方必须自行标记类型。 */
        ALL;

        boolean excludes(String orchestration) {
            return this == FORMAL && "pm-loop".equals(orchestration);
        }
    }

    /**
     * 最近一次<b>正式</b>诊断（默认 FORMAL——真实资金/复盘只认正式记录）。
     * 需要含 quick 时用 {@link #loadLatest(String, Market, String, DiagnosisScope)}。
     */
    public Optional<Map<String, Object>> loadLatest(String code, Market market, String investStyle) {
        return loadLatest(code, market, investStyle, DiagnosisScope.FORMAL);
    }

    /** 显式 scope 版本。 */
    public Optional<Map<String, Object>> loadLatest(String code, Market market, String investStyle,
                                                    DiagnosisScope scope) {
        return loadLatestInternal(code, market, investStyle, false, scope == DiagnosisScope.FORMAL)
            .filter(e -> !isFailedEntry(e));
    }

    /**
     * 当日（今天）诊断 — 只认 {@code date == 今天} 且<b>正式 DAG</b> 的条目。
     *
     * <p>为什么单独一个方法：{@link #loadLatest} 是"最近一次"语义（可能是一个月前），
     * 用来做"当日已有诊断就回显"会拿旧结论冒充今天 —— 对话里问"分析下 X"时
     * 回显 9 月的评分是不可接受的（2026-11-08 审计发现）。
     *
     * <p>2026-11-18 起排除 {@code orchestration=pm-loop}（quick 收口后 quick 结果
     * 也落账本，但对话回显只认正式 DAG —— quick 不冒充正式诊断）。
     */
    public Optional<Map<String, Object>> loadToday(String code, Market market, String investStyle) {
        return loadLatestInternal(code, market, investStyle, true, true)
            .filter(e -> !isFailedEntry(e));
    }

    /**
     * @param formalOnly true = 跳过 {@code orchestration=pm-loop} 条目（正式序列口径）；
     *                   false = 不过滤（最近一次即所查）。
     */
    private Optional<Map<String, Object>> loadLatestInternal(String code, Market market,
                                                             String investStyle, boolean todayOnly,
                                                             boolean formalOnly) {
        Path file = historyFile(market, code);
        var lines = readLines(file);
        String today = com.jujin.harness.market.TimeUtils.nowCn().toString();
        for (int i = lines.size() - 1; i >= 0; i--) {
            String line = lines.get(i).strip();
            if (line.isBlank()) continue;
            try {
                JsonObject obj = JsonUtils.parseObject(line);
                if (obj == null) continue;
                if (formalOnly && "pm-loop".equals(obj.getString("orchestration"))) continue;
                String style = obj.getString("investStyle");
                if (investStyle == null || investStyle.equals(style)
                    || canonicalStyle(investStyle).equals(style)) {
                    if (todayOnly && !today.equals(obj.getString("date"))) continue;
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
        return findCached(code, market, investStyle, fingerprint, true);
    }

    /**
     * 带过滤语义的缓存查找（2026-11-18 修复 A2 回归）。
     *
     * <p>缓存命中的匹配维度是 <b>指纹</b>（含 mode），不是 orchestration 过滤——
     * quick 结果写入 orchestration=pm-loop + 指纹，同指纹查找必须能命中它。
     * 此前固定走 FORMAL 的 loadLatest，pm-loop 条目被过滤 → quick 缓存永不命中。
     *
     * @param formalOnly true = 只认正式 DAG 条目（DAG 路径的缓存语义）；
     *                   false = 不过滤（quick 路径：pm-loop 条目可命中）
     */
    public Optional<Map<String, Object>> findCached(String code, Market market,
                                                     String investStyle, String fingerprint,
                                                     boolean formalOnly) {
        String today = TimeUtils.nowCn().format(DateTimeFormatter.ISO_DATE);
        Optional<Map<String, Object>> latest = formalOnly
            ? loadLatest(code, market, investStyle)
            : loadLatestAll(code, market);
        if (latest.isEmpty()) return Optional.empty();
        Map<String, Object> entry = latest.get();
        if (!today.equals(entry.get("date"))) return Optional.empty();
        // 整跑失败不是可用结论：仍留在账本供审计，但绝不当缓存返回（P0-1）
        if (isFailedEntry(entry)) return Optional.empty();
        String cachedFp = (String) entry.get("_fingerprint");
        if (cachedFp != null && cachedFp.equals(fingerprint)) {
            return latest;
        }
        return Optional.empty();
    }

    /** 账本条目是否整跑失败（新条目看 status，旧条目回退 failedNodes 标记）。 */
    private static boolean isFailedEntry(Map<String, Object> entry) {
        Object status = entry.get("status");
        if ("failed".equals(String.valueOf(status))) return true;
        Object failed = entry.get("failedNodes");
        return failed != null && String.valueOf(failed).contains(
            com.jujin.harness.diagnosis.DiagnosisResult.FAILED_NODE_PM_LOOP);
    }

    private static boolean isFailedJson(JsonObject obj) {
        if ("failed".equals(obj.getString("status"))) return true;
        String failed = obj.getString("failedNodes");
        return failed != null && failed.contains(
            com.jujin.harness.diagnosis.DiagnosisResult.FAILED_NODE_PM_LOOP);
    }

    /** 不过滤 orchestration 的最近一条（quick 缓存查找用）。 */
    private Optional<Map<String, Object>> loadLatestAll(String code, Market market) {
        Path file = historyFile(market, code);
        var lines = readLines(file);
        for (int i = lines.size() - 1; i >= 0; i--) {
            String line = lines.get(i).strip();
            if (line.isBlank()) continue;
            var obj = JsonUtils.parseObject(line);
            if (obj == null) continue;
            return Optional.of(obj.toMap());
        }
        return Optional.empty();
    }

    /**
     * Check if a <b>formal DAG</b> diagnosis exists for today.
     *
     * <p>2026-11-18 起排除 {@code orchestration=pm-loop}：批量诊断用它跳过"今日已有"，
     * quick 收口后 quick 结果也落账本——不排除会把对话快诊误判成正式诊断完成，
     * 整榜正式 DAG 被跳过（审计 2026-11-18 P0-2）。
     */
    public boolean existsToday(String code, Market market, String investStyle) {
        return loadLatestInternal(code, market, investStyle, false, true)
            .filter(e -> !isFailedEntry(e))
            .map(e -> TimeUtils.nowCn().toString().equals(e.get("date")))
            .orElse(false);
    }

    /**
     * 最近若干条<b>正式</b>诊断（默认 FORMAL）。
     *
     * <p>2026-11-18-R2 A2：此前这里完全没有 orchestration 过滤——quick 记录会出现在
     * 诊股历史里且前端无任何标记，用户会把它当成正式 DAG 结论。
     */
    public List<Map<String, Object>> loadRecent(String code, Market market, String investStyle, int limit) {
        return loadRecent(code, market, investStyle, limit, DiagnosisScope.FORMAL);
    }

    /** 显式 scope 版本（历史页用 ALL + 前端标记类型）。 */
    public List<Map<String, Object>> loadRecent(String code, Market market, String investStyle,
                                                int limit, DiagnosisScope scope) {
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
                if (investStyle == null || investStyle.equals(style)
                    || canonicalStyle(investStyle).equals(style)) {
                    if (scope.excludes(obj.getString("orchestration"))) continue;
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

}
