package com.jujin.harness.market.memory;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.market.DataLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 记忆存储 — cindy 模式：markdown shard 文件为真源 + SQLite FTS5 派生索引。
 *
 * <p>身份域（memory-design §2.1）：stock/pattern/digest 是 harness 的市场经验
 * （跨账户共享）；user/feedback 按 principal=accountId 隔离（用户偏好属于人）。
 * write(account, ...) 按类型强制落桶——架构保证而非约定。
 * 边界：本类是 agent 的**长期沉淀记忆**（五类型/ TTL）；对话原始流在
 * ChatSessionStore（app/chat），诊股 per-ticker 复盘在
 * analyst/memory/DiagnosisMemory——三套系统各管一类"记忆"。
 * shard 文件人可读可编辑；FTS 索引可重建（count 校验）；索引失败不阻塞写路径。
 *
 * <p>写路径：诊断收尾自动写（feedback/stock/digest）+ chat agent 经 memory_write 工具写。
 * 读路径：策展索引注入（user/feedback）+ FTS 按需搜索 + 按 ticker 匹配。
 * TTL：过期记录搜索/列表排除；物理清理由定期任务。
 */
public final class MemoryStore {

    private static final Logger LOG = LoggerFactory.getLogger(MemoryStore.class);
    private static final int MAX_CONTENT = 8_192;   // 单条硬限（cindy hardShardBytes）

    private final Database db;
    private final Path memoryDir;

    @Inject
    public MemoryStore(Database db) {
        this.db = db;
        // 2026-11-07 布局：agent 记忆属 app 级共享（原硬编码 dataRoot/shared/memory 与
        // DataLayout.memoryDir() 分裂——旧目录由 AgentApp.migrateLayout 搬运）
        this.memoryDir = DataLayout.memoryDir();
        ensureTable();
    }

    private void ensureTable() {
        db.execute("""
            CREATE TABLE IF NOT EXISTS memories (
              key        TEXT PRIMARY KEY,
              type       TEXT NOT NULL,
              title      TEXT NOT NULL,
              content    TEXT NOT NULL,
              importance INTEGER NOT NULL DEFAULT 5,
              style_tag  TEXT,
              created_at TEXT NOT NULL,
              updated_at TEXT NOT NULL,
              expires_at TEXT
            )""");
        // M1 迁移（memory-design §2.1/2.2）：principal 身份域 + hits 访问强化
        try { db.execute("ALTER TABLE memories ADD COLUMN principal TEXT NOT NULL DEFAULT 'harness'"); }
        catch (Exception ignored) { }   // 已存在
        try { db.execute("ALTER TABLE memories ADD COLUMN hits INTEGER NOT NULL DEFAULT 0"); }
        catch (Exception ignored) { }   // 已存在
        db.execute("CREATE VIRTUAL TABLE IF NOT EXISTS memory_fts USING fts5("
            + "key UNINDEXED, title, content, tokenize='unicode61')");
    }

    // ── 记录 ────────────────────────────────────────────────

    public record MemoryRecord(
        String key, String type, String title, String content,
        int importance, String styleTag,
        Instant createdAt, Instant updatedAt, Instant expiresAt,
        String principal, int hits) {

        public MemoryRecord(String key, String type, String title, String content,
                            int importance, String styleTag,
                            Instant createdAt, Instant updatedAt, Instant expiresAt) {
            this(key, type, title, content, importance, styleTag,
                createdAt, updatedAt, expiresAt, "harness", 0);
        }
    }

    /** 写入（旧签名委托——account-scoped 类型落 default 账户）。 */
    public void write(String type, String key, String title, String content,
                      int importance, String styleTag) {
        write(null, type, key, title, content, importance, styleTag);
    }

    /**
     * 写入（memory-design §2.1 主签名）。principal 由类型强制：user/feedback 落
     * account（null → default），其余强制 harness——调用方无法写错桶。
     * key 重复 = 刷新内容/importance/TTL。fail-soft：文件写失败不抛。
     */
    public void write(String account, String type, String key, String title, String content,
                      int importance, String styleTag) {
        if (!MemoryTypes.isValid(type)) throw new IllegalArgumentException("未知类型: " + type);
        if (key == null || key.isBlank()) throw new IllegalArgumentException("key 必填");
        String principal = MemoryTypes.isAccountScoped(type)
            ? (account != null && !account.isBlank() ? account : "default")
            : "harness";
        String trimmed = content != null && content.length() > MAX_CONTENT
            ? content.substring(0, MAX_CONTENT) + "…（截断）" : content;
        String now = Instant.now().toString();
        Instant expires = MemoryTypes.expiresAt(type, Instant.now());
        String hash = sha256Short(key);

        try {
            // 1. shard 文件（真源）
            Path shard = memoryDir.resolve(type + "_" + hash + ".md");
            Files.createDirectories(memoryDir);
            String frontmatter = "---\ntitle: " + esc(title) + "\ntype: " + type
                + "\nprincipal: " + principal
                + "\nimportance: " + importance + "\nkey: " + key
                + (styleTag != null && !styleTag.isBlank() ? "\nstyleTag: " + styleTag : "")
                + "\nupdatedAt: " + now + "\n---\n";
            Files.writeString(shard, frontmatter + (trimmed != null ? trimmed : ""),
                StandardCharsets.UTF_8);

            // 2. SQLite 行（检索用）
            db.execute("""
                INSERT OR REPLACE INTO memories
                  (key, type, title, content, importance, style_tag,
                   created_at, updated_at, expires_at, principal, hits)
                VALUES(?,?,?,?,?,?,COALESCE((SELECT created_at FROM memories WHERE key=?),?),
                        ?,?,?,COALESCE((SELECT hits FROM memories WHERE key=?),0))""",
                key, type, title != null ? title : "", trimmed != null ? trimmed : "",
                importance, styleTag != null && !styleTag.isBlank() ? styleTag : null,
                key, now, now, expires != null ? expires.toString() : null,
                principal, key);

            // 3. FTS 同步（先删后插，FTS5 无 ON CONFLICT）
            db.execute("DELETE FROM memory_fts WHERE key = ?", key);
            db.execute("INSERT INTO memory_fts(key, title, content) VALUES(?,?,?)",
                key, title != null ? title : "", trimmed != null ? trimmed : "");
        } catch (Exception e) {
            LOG.warn("记忆写入失败 {}: {}", key, e.getMessage());
        }
    }

    /** 按 key 读取（命中即强化 hits+1——spaced repetition，memory-design §2.2）。 */
    public MemoryRecord read(String key) {
        var rows = db.query("SELECT * FROM memories WHERE key = ?", key).list(Row.class);
        if (rows.isEmpty()) return null;
        var rec = map(rows.get(0));
        reinforce(key);
        return rec;
    }

    private void reinforce(String key) {
        try { db.execute("UPDATE memories SET hits = hits + 1 WHERE key = ?", key); }
        catch (Exception ignored) { }   // 强化失败不影响读
    }

    /** 按类型列出（TTL 未过期的，新→旧）。 */
    public List<MemoryRecord> list(String type, int limit) {
        String now = Instant.now().toString();
        return db.query("SELECT * FROM memories WHERE type = ? "
                + "AND (expires_at IS NULL OR expires_at > ?) "
                + "ORDER BY updated_at DESC LIMIT ?", type, now, limit)
            .list(Row.class).stream().map(MemoryStore::map).toList();
    }

    /** 按 ticker 匹配 stock 类型记忆（key 含 ticker 或 content 含 ticker）。 */
    public List<MemoryRecord> byTicker(String code, int limit) {
        String now = Instant.now().toString();
        String pattern = "%" + code + "%";
        return db.query("SELECT * FROM memories WHERE type IN ('stock','feedback') "
                + "AND (key LIKE ? OR content LIKE ?) "
                + "AND (expires_at IS NULL OR expires_at > ?) "
                + "ORDER BY updated_at DESC LIMIT ?", pattern, pattern, now, limit)
            .list(Row.class).stream().map(MemoryStore::map).toList();
    }

    /** 策展索引注入（账户并集：user/feedback 取 account+harness，其余 harness）。 */
    public List<MemoryRecord> curatedIndex(String account, int maxPerType) {
        var out = new ArrayList<MemoryRecord>();
        String now = Instant.now().toString();
        String acct = accountOr(account);
        for (String type : MemoryTypes.CURATED) {
            String scope = MemoryTypes.isAccountScoped(type)
                ? "AND (principal = '" + acct + "' OR principal = 'harness')"
                : "AND principal = 'harness'";
            out.addAll(db.query("SELECT * FROM memories WHERE type = ? " + scope
                    + "AND (expires_at IS NULL OR expires_at > ?) "
                    + "ORDER BY importance DESC, updated_at DESC LIMIT ?",
                type, now, maxPerType).list(Row.class).stream().map(MemoryStore::map).toList());
        }
        return out;
    }

    /** 策展索引注入 — 全部 user + feedback + type='stock' 的 top N（TTL 未过期）。 */
    public List<MemoryRecord> curatedIndex(int maxPerType) {
        var out = new ArrayList<MemoryRecord>();
        String now = Instant.now().toString();
        for (String type : MemoryTypes.CURATED) {
            out.addAll(db.query("SELECT * FROM memories WHERE type = ? "
                    + "AND (expires_at IS NULL OR expires_at > ?) "
                    + "ORDER BY importance DESC, updated_at DESC LIMIT ?",
                type, now, maxPerType).list(Row.class).stream().map(MemoryStore::map).toList());
        }
        return out;
    }

    /** 排序权重（memory-design §2.2）。 */
    static final double W_TEXT = 0.45, W_RECENCY = 0.25, W_IMPORTANCE = 0.20, W_REINFORCE = 0.10;

    /**
     * 混合排序检索（memory-design §2.2 主签名）。
     * 候选 = FTS MATCH ∪ LIKE 兜底；域 = account 记忆 ∪ harness 全局；命中强化 hits。
     * score = 0.45·text + 0.25·recency(half-life by type) + 0.20·importance + 0.10·ln(1+hits)。
     *
     * @return 排序后的 (record, score) 对
     */
    public record Scored(MemoryRecord rec, double score) {}

    public List<Scored> searchRanked(String query, String account, int limit) {
        if (query == null || query.isBlank() || limit <= 0) return List.of();
        ensureTable();
        String now = Instant.now().toString();
        var merged = new LinkedHashMap<String, MemoryRecord>();
        var textScores = new java.util.HashMap<String, Double>();

        // per-term 匹配（多词查询 = OR 语义：任一词命中即候选，textScore = 命中率）
        var terms = java.util.Arrays.stream(query.strip().split("\\s+"))
            .map(String::strip).filter(t -> !t.isEmpty()).distinct().limit(6).toList();
        try {
            for (String term : terms) {
                for (Row r : db.query("SELECT m.* FROM memory_fts f JOIN memories m ON m.key = f.key "
                        + "WHERE memory_fts MATCH ? AND (m.expires_at IS NULL OR m.expires_at > ?) "
                        + "AND (m.principal = ? OR m.principal = 'harness') LIMIT ?",
                    escapePhrase(term), now, accountOr(account), limit * 3).list(Row.class)) {
                    var rec = map(r);
                    merged.putIfAbsent(rec.key(), rec);
                    textScores.merge(rec.key(), 1.0 / terms.size(), Math::max);
                }
            }
        } catch (Exception ignored) { }
        try {
            for (String term : terms) {
                String like = "%" + likeEscape(term) + "%";
                for (Row r : db.query("SELECT * FROM memories WHERE "
                        + "(title LIKE ? ESCAPE '\\' OR content LIKE ? ESCAPE '\\') "
                        + "AND (expires_at IS NULL OR expires_at > ?) "
                        + "AND (principal = ? OR principal = 'harness') LIMIT ?",
                    like, like, now, accountOr(account), limit * 3).list(Row.class)) {
                    var rec = map(r);
                    merged.putIfAbsent(rec.key(), rec);
                    boolean titleHit = rec.title() != null && rec.title().toLowerCase()
                        .contains(term.toLowerCase());
                    textScores.merge(rec.key(), (titleHit ? 0.8 : 0.6) / terms.size(), Math::max);
                }
            }
        } catch (Exception ignored) { }

        var scored = new ArrayList<Scored>();
        for (var rec : merged.values()) {
            double text = textScores.getOrDefault(rec.key(), 0.0);
            double halfLife = Math.max(1, MemoryTypes.halfLifeDays(rec.type()));
            double days = rec.updatedAt() == null ? 365
                : Duration.between(rec.updatedAt(), Instant.now()).toHours() / 24.0;
            double recency = Math.exp(-days * Math.log(2) / halfLife);
            double importance = Math.min(1.0, rec.importance() / 5.0);
            double reinforcement = Math.min(1.0, Math.log1p(rec.hits()) / 3.0);
            double score = W_TEXT * text + W_RECENCY * recency
                + W_IMPORTANCE * importance + W_REINFORCE * reinforcement;
            scored.add(new Scored(rec, score));
        }
        scored.sort((a, b) -> Double.compare(b.score(), a.score()));
        var top = scored.stream().limit(limit).toList();
        for (var t : top) reinforce(t.rec().key());
        return top;
    }

    private static String accountOr(String account) {
        return account != null && !account.isBlank() ? account : "default";
    }

    /** 全文搜索 — FTS MATCH + LIKE 兜底，TTL 过滤。 */
    public List<MemoryRecord> search(String query, int limit) {
        if (query == null || query.isBlank() || limit <= 0) return List.of();
        ensureTable();
        String now = Instant.now().toString();
        var merged = new LinkedHashMap<String, MemoryRecord>();

        try {
            String phrase = escapePhrase(query.strip());
            for (Row r : db.query("SELECT m.* FROM memory_fts f JOIN memories m ON m.key = f.key "
                    + "WHERE memory_fts MATCH ? AND (m.expires_at IS NULL OR m.expires_at > ?) "
                    + "LIMIT ?", phrase, now, limit).list(Row.class)) {
                var rec = map(r);
                merged.putIfAbsent(rec.key(), rec);
            }
        } catch (Exception ignored) { }
        try {
            String like = "%" + likeEscape(query.strip()) + "%";
            for (Row r : db.query("SELECT * FROM memories WHERE "
                    + "(title LIKE ? ESCAPE '\\' OR content LIKE ? ESCAPE '\\') "
                    + "AND (expires_at IS NULL OR expires_at > ?) LIMIT ?",
                like, like, now, limit).list(Row.class)) {
                var rec = map(r);
                merged.putIfAbsent(rec.key(), rec);
            }
        } catch (Exception ignored) { }

        return List.copyOf(merged.values()).stream().limit(limit).toList();
    }

    /**
     * 观测统计（memory-design §4 M3）：类型存量 / principal 分布 / hits 榜 /
     * 过期未清存量——GET /api/memory/stats 消费。
     */
    public Map<String, Object> stats() {
        var now = Instant.now().toString();
        var out = new LinkedHashMap<String, Object>();
        var byType = new LinkedHashMap<String, Integer>();
        var byPrincipal = new LinkedHashMap<String, Integer>();
        int total = 0, expired = 0;
        for (Row r : db.query("SELECT type, principal, expires_at, hits, key, title FROM memories")
                .list(Row.class)) {
            total++;
            byType.merge(r.string("type"), 1, Integer::sum);
            byPrincipal.merge(r.string("principal") != null ? r.string("principal") : "harness",
                1, Integer::sum);
            String exp = r.string("expires_at");
            if (exp != null && exp.compareTo(now) <= 0) expired++;
        }
        out.put("total", total);
        out.put("byType", byType);
        out.put("byPrincipal", byPrincipal);
        out.put("expiredPendingPurge", expired);
        var topHits = db.query("SELECT key, type, hits FROM memories ORDER BY hits DESC LIMIT 10")
            .list(Row.class).stream().map(r -> Map.of(
                "key", r.string("key") != null ? r.string("key") : "",
                "type", r.string("type") != null ? r.string("type") : "",
                "hits", r.integer("hits") != null ? r.integer("hits") : 0)).toList();
        out.put("topHits", topHits);
        return out;
    }

    /** 删除记忆（物理删 shard + 行 + FTS）。 */
    public void delete(String key) {
        String hash = sha256Short(key);
        try { Files.deleteIfExists(memoryDir.resolve("*_" + hash + ".md")); } catch (Exception ignored) { }
        db.execute("DELETE FROM memories WHERE key = ?", key);
        db.execute("DELETE FROM memory_fts WHERE key = ?", key);
    }

    /** 清理过期记忆（定期任务调用）。 */
    public int purgeExpired() {
        String now = Instant.now().toString();
        return db.execute("DELETE FROM memories WHERE expires_at IS NOT NULL AND expires_at <= ?",
            now).rows();
    }

    // ── helpers ─────────────────────────────────────────────

    /** 测试专用：把 updatedAt 拨回 N 天前（排序 recency 因子的可测性）。 */
    public void backdateForTest(String key, int days) {
        Instant back = Instant.now().minus(days, ChronoUnit.DAYS);
        db.execute("UPDATE memories SET updated_at = ? WHERE key = ?", back.toString(), key);
    }

    private static MemoryRecord map(Row r) {
        String exp = r.string("expires_at");
        return new MemoryRecord(
            r.string("key"), r.string("type"), r.string("title"), r.string("content"),
            r.integer("importance") != null ? r.integer("importance") : 5,
            r.string("style_tag"),
            parseOr(r.string("created_at")), parseOr(r.string("updated_at")),
            exp != null ? Instant.parse(exp) : null,
            r.string("principal") != null ? r.string("principal") : "harness",
            r.integer("hits") != null ? r.integer("hits") : 0);
    }

    private static Instant parseOr(String s) {
        try { return s != null ? Instant.parse(s) : null; } catch (Exception e) { return null; }
    }

    private static String esc(String s) { return s != null ? s.replace("\n", " ") : ""; }

    private static String sha256Short(String input) {
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] h = md.digest(input.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString().substring(0, 16);
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static String escapePhrase(String q) {
        return java.util.Arrays.stream(q.strip().split("\\s+"))
            .map(t -> "\"" + t.replace("\"", "\"\"") + "\"")
            .reduce((a, b) -> a + " " + b).orElse("\"\"");
    }

    static String likeEscape(String q) {
        return q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
