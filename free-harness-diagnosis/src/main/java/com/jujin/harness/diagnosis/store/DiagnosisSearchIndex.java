package com.jujin.harness.diagnosis.store;
import com.jujin.harness.market.store.db.AppDatabases;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 诊断历史 FTS5 派生索引（cindy memory 模式：文件为真源，索引可重建）。
 *
 * <p>借 cindy `memory/fts.ts` + `localDb` 的三条纪律：
 * <ol>
 *   <li>JSONL 文件是真源——索引坏了随时全量重建；写路径失败只告警不阻塞保存</li>
 *   <li>count 校验触发重建：meta 里记已索引行数，与文件行数不符（含首次）即重建</li>
 *   <li><b>CJK 双路</b>：unicode61 把连续中文当一个 token，MATCH 搜不到子串——
 *       MATCH（转义短语）与 LIKE 兜底并行，结果按 (code,date) 去重</li>
 * </ol>
 *
 * <p>FTS5 行不删除（诊断条目只追加），重建前 TRUNCATE。索引失败永不影响主保存路径。
 */
public final class DiagnosisSearchIndex {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisSearchIndex.class);

    private final Database db;
    private final Path historyDir;
    private volatile boolean checked;

    @Inject
    public DiagnosisSearchIndex(com.jujin.harness.market.store.db.AppDatabases agent) {
        this(agent.diagnosisIndex(), com.jujin.harness.kernel.DataLayout.diagnosisDir());
    }

    /** 测试用直接构造：historyDir 为 JSONL 真源目录（其下 history/ 存条目文件）。 */
    public DiagnosisSearchIndex(Database db, Path baseDir) {
        this.db = db;
        this.historyDir = baseDir.resolve("history");
    }

    private void ensureTable() {
        String ddl = "CREATE VIRTUAL TABLE IF NOT EXISTS diagnosis_fts USING fts5("
            + "code, name, date, decision, style, content, revision UNINDEXED,"
            + " tokenize='unicode61')";
        db.execute(ddl);
        db.execute("CREATE TABLE IF NOT EXISTS diagnosis_fts_meta (k TEXT PRIMARY KEY, v TEXT NOT NULL)");
        // 旧索引没有 revision 列；FTS5 不支持 ALTER，丢弃后由 sanityCheck 从 JSONL 重建。
        // 用 PRAGMA 探测列存在性，不用 `SELECT … LIMIT 0` 吃异常（会打 WARN + 堆栈）。
        boolean hasRevision = false;
        for (Row r : db.query("PRAGMA table_info(diagnosis_fts)").list(Row.class)) {
            if ("revision".equals(r.asString("name"))) { hasRevision = true; break; }
        }
        if (!hasRevision) {
            LOG.info("诊断索引缺少 revision 列，重建 FTS 表");
            db.execute("DROP TABLE IF EXISTS diagnosis_fts");
            db.execute(ddl);
            setMeta("indexed", "0");
            checked = false;
        }
    }

    /** 保存路径的写穿透（full 条目形状 = JsonlDiagnosisStore.serializeFull）。 */
    public void index(Map<String, Object> full) {
        try {
            ensureTable();
            Object codeObj = full.get("code");
            String code = codeObj != null ? String.valueOf(codeObj) : null;
            if (code == null || code.isBlank()) return;
            String content = String.join("\n",
                nz(full, "reasoning"), nz(full, "investmentPlan"), nz(full, "tradingPlan"),
                nz(full, "keyFactor"), nz(full, "dissentRuling"), nz(full, "invalidation"),
                nz(full, "confidenceBasis"), nz(full, "debateSummary"), nz(full, "riskDebateSummary"),
                nz(full, "industry"), nz(full, "conceptTags"));
            String revision = nz(full, "_revision");
            if (revision.isBlank()) {
                // 兼容没有 _revision 的旧条目：timestamp+风格+正文指纹作为稳定修订键。
                revision = nz(full, "timestamp") + "|" + nz(full, "investStyle")
                    + "|" + Integer.toHexString(content.hashCode());
            }
            db.execute("INSERT INTO diagnosis_fts(code, name, date, decision, style, content, revision) "
                    + "VALUES(?,?,?,?,?,?,?)",
                code, nz(full, "name"), nz(full, "date"), nz(full, "decision"),
                nz(full, "investStyle"), content, revision);
            bumpMeta(1);
        } catch (Exception e) {
            LOG.warn("诊断索引写入失败（不影响主路径）: {}", e.getMessage());
        }
    }

    /**
     * 全文搜索 — MATCH + LIKE 双路，(code,date) 去重，新→旧。
     * 返回条目形状与 {@code JsonlDiagnosisStore.parseEntry} 对齐的子集。
     */
    public List<Map<String, Object>> search(String query, int limit) {
        if (query == null || query.isBlank() || limit <= 0) return List.of();
        ensureTable();
        sanityCheck();
        String q = query.strip();
        var merged = new LinkedHashMap<String, Map<String, Object>>();

        // 路 1：FTS MATCH（短语转义；语法错误静默降级）
        try {
            // 不在这里 LIMIT：截断发生在按 revision 合并之前，会把同日多个修订
            // 提前压成一条，导致更早的股票永远不出现；最终统一在合并后截断。
            for (Row r : db.query("SELECT code, name, date, decision, style, content, revision "
                    + "FROM diagnosis_fts WHERE diagnosis_fts MATCH ? "
                    + "ORDER BY date DESC", escapePhrase(q))
                    .list(Row.class)) {
                merged.putIfAbsent(revisionKey(r), rowToMap(r, 1.0));
            }
        } catch (Exception e) {
            LOG.debug("FTS MATCH 失败（转 LIKE 兜底）: {}", e.getMessage());
        }

        // 路 2：LIKE 兜底（CJK 子串必经之路；不设 LIMIT 防截断 bug——cindy fts.ts 教训）
        try {
            String like = "%" + likeEscape(q) + "%";
            for (Row r : db.query("SELECT code, name, date, decision, style, content, revision "
                    + "FROM diagnosis_fts WHERE content LIKE ? ESCAPE '\\' "
                    + "OR name LIKE ? ESCAPE '\\' OR code LIKE ? ESCAPE '\\' "
                    + "ORDER BY date DESC", like, like, like).list(Row.class)) {
                String key = revisionKey(r);
                if (!merged.containsKey(key)) merged.put(key, rowToMap(r, 0.5));
            }
        } catch (Exception e) {
            LOG.warn("FTS LIKE 兜底失败: {}", e.getMessage());
        }

        // 同日同股的修订数与展开列表：入口可先显示一条，再展开全部修订。
        var groups = new LinkedHashMap<String, java.util.List<Map<String, Object>>>();
        for (var m : merged.values()) {
            String key = m.get("code") + "|" + m.get("date");
            groups.computeIfAbsent(key, k -> new java.util.ArrayList<>()).add(m);
        }
        for (var group : groups.values()) {
            var revisions = group.stream().map(m -> {
                var r = new LinkedHashMap<String, Object>();
                r.put("revision", m.get("revision"));
                r.put("decision", m.get("decision"));
                r.put("style", m.get("style"));
                return r;
            }).toList();
            for (var m : group) {
                m.put("revisionCount", revisions.size());
                m.put("relatedRevisions", revisions);
            }
        }
        return merged.values().stream()
            .sorted((a, b) -> {
                int byScore = Double.compare((double) b.get("_score"), (double) a.get("_score"));
                if (byScore != 0) return byScore;
                return String.valueOf(b.get("date")).compareTo(String.valueOf(a.get("date")));
            })
            .limit(limit)
            .map(m -> { m.remove("_score"); return m; })
            .toList();
    }

    /** count 校验：meta 行数 ≠ 文件行数 → 全量重建（首次/索引丢失/文件迁移）。 */
    private synchronized void sanityCheck() {
        if (checked) return;
        checked = true;
        try {
            ensureTable();
            long indexed = Long.parseLong(meta("indexed", "0"));
            long files = countHistoryLines();
            if (indexed == files) return;
            if (files > 0) {
                LOG.info("诊断索引重建: meta={} 文件行数={}", indexed, files);
                rebuild(files);
            }
        } catch (Exception e) {
            LOG.warn("诊断索引 sanityCheck 失败（搜索退化为空）: {}", e.getMessage());
        }
    }

    private long countHistoryLines() throws Exception {
        if (!Files.isDirectory(historyDir)) return 0;
        long n = 0;
        try (Stream<Path> s = Files.list(historyDir)) {
            for (Path f : s.filter(p -> p.getFileName().toString().endsWith(".jsonl")).toList()) {
                n += Files.readAllLines(f, StandardCharsets.UTF_8).stream()
                    .filter(line -> !line.isBlank()).count();
            }
        }
        return n;
    }

    /** 全量重建：TRUNCATE → 逐文件逐行解析 → 批量插入。 */
    synchronized void rebuild(long expected) {
        try {
            ensureTable();
            db.execute("DELETE FROM diagnosis_fts");
            long n = 0;
            if (Files.isDirectory(historyDir)) {
                try (Stream<Path> s = Files.list(historyDir)) {
                    for (Path f : s.filter(p -> p.getFileName().toString().endsWith(".jsonl")).toList()) {
                        for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                            if (line.isBlank()) continue;
                            try {
                                JsonObject o = JsonUtils.parseObject(line.strip());
                                if (o == null) continue;
                                Map<String, Object> m = o.toMap();
                                index(m);
                                n++;
                            } catch (Exception e) {
                                LOG.debug("重建跳过坏行 {}: {}", f.getFileName(), e.getMessage());
                            }
                        }
                    }
                }
            }
            setMeta("indexed", String.valueOf(n));
            LOG.info("诊断索引重建完成: {} 行（预期 {}）", n, expected);
        } catch (Exception e) {
            LOG.warn("诊断索引重建失败: {}", e.getMessage());
        }
    }

    private String meta(String k, String def) {
        return db.query("SELECT v FROM diagnosis_fts_meta WHERE k = ?", k)
            .one(Row.class).map(r -> r.asString("v")).orElse(def);
    }

    private void setMeta(String k, String v) {
        db.execute("INSERT OR REPLACE INTO diagnosis_fts_meta(k, v) VALUES(?,?)", k, v);
    }

    private void bumpMeta(int delta) {
        try {
            long cur = Long.parseLong(meta("indexed", "0"));
            setMeta("indexed", String.valueOf(cur + delta));
        } catch (Exception ignored) { }
    }

    /** MATCH 短语转义：拆词逐个双引号（防注入 FTS 语法）。 */
    static String escapePhrase(String q) {
        return String.join(" ", q.strip().split("\\s+")).isEmpty()
            ? "\"\"" :
            java.util.Arrays.stream(q.strip().split("\\s+"))
                .map(t -> "\"" + t.replace("\"", "\"\"") + "\"")
                .reduce((a, b) -> a + " " + b).orElse("\"\"");
    }

    static String likeEscape(String q) {
        return q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static String nz(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v != null ? String.valueOf(v) : "";
    }

    /** 修订键必须包含 revision：同日同股的相反风格/更正版本不能互相吞掉。 */
    private static String revisionKey(Row r) {
        String revision = r.asString("revision");
        return r.asString("code") + "|" + r.asString("date") + "|"
            + (revision != null && !revision.isBlank() ? revision : "-");
    }

    private static Map<String, Object> rowToMap(Row r, double score) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", r.asString("code"));
        m.put("name", r.asString("name"));
        m.put("date", r.asString("date"));
        m.put("decision", r.asString("decision"));
        m.put("style", r.asString("style"));
        m.put("revision", r.asString("revision"));
        String content = r.asString("content");
        m.put("excerpt", content != null && content.length() > 200
            ? content.substring(0, 200) + "…" : content);
        m.put("_score", score);
        return m;
    }
}
