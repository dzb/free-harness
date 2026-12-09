package com.jujin.harness.infra.memory;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.kernel.DataLayout;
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
 * 读路径：searchRanked 四因子排序（memory-design §2.2）+ curatedIndex 策展索引。
 * TTL：过期记录搜索/列表排除；物理清理由每日 04:00 purgeExpired（行删除）。
 * SQLite 行为检索真源；shard 文件是人可读导出（改文件不会回灌库）。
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
              expires_at TEXT,
              principal  TEXT NOT NULL DEFAULT 'harness',
              hits       INTEGER NOT NULL DEFAULT 0
            )""");
        // M1 迁移（memory-design §2.1/2.2）：principal 身份域 + hits 访问强化。
        // 先查 PRAGMA 再 ALTER：旧实现每次 searchRanked 都盲 ALTER 一次，
        // 已存在列时 SQLite 抛 duplicate column，日志被堆栈刷屏（2026-12-09 实测）。
        try {
            var cols = columns();
            if (!cols.contains("principal")) {
                try { db.execute("ALTER TABLE memories ADD COLUMN principal TEXT NOT NULL DEFAULT 'harness'"); }
                catch (Exception e) { LOG.warn("memories.principal 迁移失败: {}", e.getMessage()); }
            }
            if (!cols.contains("hits")) {
                try { db.execute("ALTER TABLE memories ADD COLUMN hits INTEGER NOT NULL DEFAULT 0"); }
                catch (Exception e) { LOG.warn("memories.hits 迁移失败: {}", e.getMessage()); }
            }
            // 迁移校验——ALTER 真失败（locked 等）时后续 INSERT 会静默丢写，必须告警（审计 P2-4）
            var after = columns();
            if (!after.contains("principal") || !after.contains("hits"))
                LOG.error("memories 表迁移未完成（缺 principal/hits 列）——记忆写入将失败！");
        } catch (Exception e) { LOG.warn("memories 迁移校验失败: {}", e.getMessage()); }
        db.execute("CREATE VIRTUAL TABLE IF NOT EXISTS memory_fts USING fts5("
            + "key UNINDEXED, title, content, tokenize='unicode61')");
    }

    private java.util.List<String> columns() {
        return db.query("PRAGMA table_info(memories)").list(Row.class).stream()
            .map(r -> r.asString("name")).toList();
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
    public boolean write(String type, String key, String title, String content,
                      int importance, String styleTag) {
        return write(null, type, key, title, content, importance, styleTag);
    }

    /**
     * 写入（memory-design §2.1 主签名）。principal 由类型强制：user/feedback 落
     * account（null → default），其余强制 harness——调用方无法写错桶。
     * key 重复 = 刷新内容/importance/TTL。fail-soft：文件写失败不抛。
     */
    public boolean write(String account, String type, String key, String title, String content,
                      int importance, String styleTag) {
        if (!MemoryTypes.isValid(type)) throw new IllegalArgumentException("未知类型: " + type);
        if (key == null || key.isBlank()) throw new IllegalArgumentException("key 必填");
        String principal = MemoryTypes.isAccountScoped(type)
            ? (account != null && !account.isBlank() ? account : "default")
            : "harness";
        String trimmed = content != null && content.length() > MAX_CONTENT
            ? content.substring(0, MAX_CONTENT) + "…（截断）" : content;
        String now = Instant.now().toString();
        Instant expires = MemoryTypes.expiresAt(type, importance, Instant.now());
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
            return true;
        } catch (Exception e) {
            LOG.warn("记忆写入失败 {}: {}", key, e.getMessage());
            return false;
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

    /** 存在性检查（不强化 hits——内部逻辑探存在性不得污染 spaced-repetition 信号，审计 P2-9）。 */
    public boolean exists(String key) {
        var rows = db.query("SELECT key FROM memories WHERE key = ?", key).list(Row.class);
        return !rows.isEmpty();
    }

    private void reinforce(String key) {
        try { db.execute("UPDATE memories SET hits = hits + 1 WHERE key = ?", key); }
        catch (Exception ignored) { }   // 强化失败不影响读
    }

    /** 按类型列出（TTL 未过期的，新→旧）——账户域类型过滤 principal（审计 P1：先过滤后 LIMIT）。 */
    public List<MemoryRecord> list(String type, String account, int limit) {
        String now = Instant.now().toString();
        String scope = MemoryTypes.isAccountScoped(type)
            ? "AND (principal = ? OR principal = 'harness') "
            : "AND principal = 'harness' ";
        String acct = account != null && !account.isBlank() ? account : "default";
        boolean scoped = MemoryTypes.isAccountScoped(type);
        Object[] params = scoped ? new Object[]{type, acct, now, limit}
            : new Object[]{type, now, limit};
        return db.query("SELECT * FROM memories WHERE type = ? " + scope
                + "AND (expires_at IS NULL OR expires_at > ?) "
                + "ORDER BY updated_at DESC LIMIT ?", params)
            .list(Row.class).stream().map(MemoryStore::map).toList();
    }


    /** 策展索引注入（账户并集：user/feedback 取 account+harness，其余 harness）。 */
    public List<MemoryRecord> curatedIndex(String account, int maxPerType) {
        var out = new ArrayList<MemoryRecord>();
        String now = Instant.now().toString();
        String acct = accountOr(account);
        for (String type : MemoryTypes.CURATED) {
            boolean scoped = MemoryTypes.isAccountScoped(type);
            out.addAll(db.query("SELECT * FROM memories WHERE type = ? "
                    + (scoped ? "AND (principal = ? OR principal = 'harness') " : "AND principal = 'harness' ")
                    + "AND (expires_at IS NULL OR expires_at > ?) "
                    + "ORDER BY importance DESC, updated_at DESC LIMIT ?",
                scoped ? new Object[]{type, acct, now, maxPerType}
                    : new Object[]{type, now, maxPerType})
                .list(Row.class).stream().map(MemoryStore::map).toList());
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
        String now = Instant.now().toString();
        var merged = new LinkedHashMap<String, MemoryRecord>();
        var textScores = new java.util.HashMap<String, Double>();

        // per-term 匹配（多词查询 = OR 语义：任一词命中即候选，textScore = 命中率累加封顶 1.0）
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
                    textScores.merge(rec.key(), 1.0 / terms.size(), Double::sum);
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
                    textScores.merge(rec.key(), (titleHit ? 0.8 : 0.6) / terms.size(), Double::sum);
                }
            }
        } catch (Exception ignored) { }

        var scored = new ArrayList<Scored>();
        for (var rec : merged.values()) {
            double text = Math.min(1.0, textScores.getOrDefault(rec.key(), 0.0));
            double halfLife = Math.max(1, MemoryTypes.halfLifeDays(rec.type()));
            double days = Math.max(0, rec.updatedAt() == null ? 365
                : Duration.between(rec.updatedAt(), Instant.now()).toHours() / 24.0);   // 时钟回拨 clamp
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
            byType.merge(r.asString("type"), 1, Integer::sum);
            byPrincipal.merge(r.asString("principal") != null ? r.asString("principal") : "harness",
                1, Integer::sum);
            String exp = r.asString("expires_at");
            if (exp != null && exp.compareTo(now) <= 0) expired++;
        }
        out.put("total", total);
        out.put("byType", byType);
        out.put("byPrincipal", byPrincipal);
        out.put("expiredPendingPurge", expired);
        var topHits = db.query("SELECT key, type, hits FROM memories ORDER BY hits DESC LIMIT 10")
            .list(Row.class).stream().map(r -> Map.of(
                "key", r.asString("key") != null ? r.asString("key") : "",
                "type", r.asString("type") != null ? r.asString("type") : "",
                "hits", r.asInt("hits") != null ? r.asInt("hits") : 0)).toList();
        out.put("topHits", topHits);
        return out;
    }

    /** shard 文件路径 = {type}_{hash}.md —— 与 write 的命名规则同源。 */
    private Path shardPath(String type, String hash) {
        return memoryDir.resolve(type + "_" + hash + ".md");
    }

    /** 删除记忆（物理删 shard + 行 + FTS）。 */
    public void delete(String key) {
        String hash = sha256Short(key);
        // type 在行里——先查再删 shard（旧实现 resolve("*_"+hash) 是字面量星号，
        // 永不匹配 → 每次删除都留孤儿 .md 文件，2026-11-14 审计 P0-1）
        String type = db.query("SELECT type FROM memories WHERE key = ?", key)
            .one(Row.class).map(r -> r.asString("type")).orElse(null);
        if (type != null) {
            try { Files.deleteIfExists(shardPath(type, hash)); }
            catch (Exception ignored) { }
        }
        db.execute("DELETE FROM memories WHERE key = ?", key);
        db.execute("DELETE FROM memory_fts WHERE key = ?", key);
    }

    /** 清理过期记忆（定期任务调用）。 */
    public int purgeExpired() {
        String now = Instant.now().toString();
        // 先读出将过期的 (type, key) —— shard 文件与行同删（孤儿 shard 是真源泄漏）
        var doomed = db.query(
                "SELECT type, key FROM memories WHERE expires_at IS NOT NULL AND expires_at <= ?",
                now).list(Row.class).stream()
            .map(r -> new String[]{ r.asString("type"), r.asString("key") }).toList();
        int n = 0;
        for (String[] tk : doomed) {
            try {
                Files.deleteIfExists(shardPath(tk[0], sha256Short(tk[1])));
                db.execute("DELETE FROM memories WHERE key = ?", tk[1]);
                db.execute("DELETE FROM memory_fts WHERE key = ?", tk[1]);
                n++;
            } catch (Exception e) {
                LOG.warn("过期记忆清理失败 key={}: {}", tk[1], e.getMessage());
            }
        }
        return n;
    }

    // ── helpers ─────────────────────────────────────────────

    /** 测试专用：把 updatedAt 拨回 N 天前（排序 recency 因子的可测性）。 */
    public void backdateForTest(String key, int days) {
        Instant back = Instant.now().minus(days, ChronoUnit.DAYS);
        db.execute("UPDATE memories SET updated_at = ? WHERE key = ?", back.toString(), key);
    }

    private static MemoryRecord map(Row r) {
        String exp = r.asString("expires_at");
        return new MemoryRecord(
            r.asString("key"), r.asString("type"), r.asString("title"), r.asString("content"),
            r.asInt("importance") != null ? r.asInt("importance") : 5,
            r.asString("style_tag"),
            parseOr(r.asString("created_at")), parseOr(r.asString("updated_at")),
            exp != null ? Instant.parse(exp) : null,
            r.asString("principal") != null ? r.asString("principal") : "harness",
            r.asInt("hits") != null ? r.asInt("hits") : 0);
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
