package com.jujin.harness.market.migration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * harness.db 拆库迁移 — 公共表 → market.db，用户表 → registry.db（2026-11-07 layout 重构）。
 *
 * <p>通用 ATTACH 方案：连旧库 → ATTACH 两个目标 → 按路由表逐表
 * "DDL 复制（含索引/虚拟表）→ INSERT SELECT → 行数校验" → 旧库改名留档。
 * 一次性；幂等（market.db 已存在即跳过）。
 *
 * <p>路由判据 = 所有权重构：公共表（行情/因子/财务/事件/universe/覆盖账本，可再生）
 * → market.db；用户表（accounts 注册表/验证账本/回测 runs/诊断 FTS/遗留账号域行，
 * 不可再生）→ registry.db。未知表默认 market（宁错杀进公共——可再生侧）。
 */
public final class DatabaseSplitMigration {

    private static final Logger LOG = LoggerFactory.getLogger(DatabaseSplitMigration.class);

    private static final java.util.Set<String> PUBLIC = java.util.Set.of(
        "kline_daily", "kline_weekly", "kline_monthly", "kline_index",
        "factor_daily", "fin_data", "corporate_events", "universe",
        "data_coverage", "_migrations");
    private static final java.util.Set<String> USER = java.util.Set.of(
        "accounts", "invalidation_tickets", "backtest_runs",
        "diagnosis_fts", "diagnosis_fts_meta",
        "account_watchlist", "portfolio_holdings", "portfolio_trades");

    private DatabaseSplitMigration() {}

    /** 是否需要拆库。 */
    public static boolean needed(Path sqliteDir) {
        return Files.exists(sqliteDir.resolve("harness.db"))
            && (!Files.exists(sqliteDir.resolve("market.db"))
                || !Files.exists(sqliteDir.resolve("registry.db")));
    }

    /** 执行拆库。失败只清理本次新建的半成品目标库，原样保留旧库和已存在目标库。 */
    public static void run(Path sqliteDir) throws Exception {
        boolean marketExisted = Files.exists(sqliteDir.resolve("market.db"));
        boolean userExisted = Files.exists(sqliteDir.resolve("registry.db"));
        try {
            run0(sqliteDir);
        } catch (Exception e) {
            // needed() 以目标库是否存在判重入；只能删掉本次新建的那一份。
            if (!marketExisted) deleteDbFamily(sqliteDir, "market.db");
            if (!userExisted) deleteDbFamily(sqliteDir, "registry.db");
            throw e;
        }
    }

    private static void deleteDbFamily(Path dir, String name) {
        for (String f : new String[]{name, name + "-wal", name + "-shm"}) {
            try { Files.deleteIfExists(dir.resolve(f)); } catch (Exception ignored) { }
        }
    }

    private static void run0(Path sqliteDir) throws Exception {
        Path oldDb = sqliteDir.resolve("harness.db");
        Path marketDb = sqliteDir.resolve("market.db");
        Path userDb = sqliteDir.resolve("registry.db");
        LOG.info("数据库拆库开始: {} → market.db + registry.db", oldDb.getFileName());

        Class.forName("org.sqlite.JDBC");
        try (Connection old = DriverManager.getConnection("jdbc:sqlite:" + oldDb)) {
            try (Statement st = old.createStatement()) {
                st.execute("PRAGMA wal_checkpoint(TRUNCATE)");
            }
            try (Statement st = old.createStatement()) {
                st.execute("ATTACH DATABASE '" + marketDb + "' AS mkt");
                st.execute("ATTACH DATABASE '" + userDb + "' AS usr");

                var tables = new LinkedHashMap<String, String>();   // name → create sql
                try (ResultSet rs = st.executeQuery(
                        "SELECT name, sql FROM sqlite_master WHERE type='table' "
                        + "AND name NOT LIKE 'sqlite_%'")) {
                    while (rs.next()) tables.put(rs.getString(1), rs.getString(2));
                }

                for (var e : tables.entrySet()) {
                    String name = e.getKey();
                    String target = PUBLIC.contains(name) ? "mkt"
                        : USER.contains(name) ? "usr" : "mkt";   // 未知表默认公共（可再生侧）
                    String ddl = qualify(e.getValue(), target, name);
                    st.execute(ddl);
                    try (Statement ins = old.createStatement()) {
                        int n = ins.executeUpdate(
                            "INSERT OR REPLACE INTO " + target + ".\"" + name + "\" "
                            + "SELECT * FROM main.\"" + name + "\"");
                        LOG.info("拆库: {} → {} ({} 行)", name, target, n);
                    }
                }

                // 索引与触发器随表走（先收集后执行——同一 Statement 上边迭代
                // ResultSet 边 execute 会关游标，实测 "stmt pointer is closed"）
                record IdxSql(String name, String tbl, String sql) {}
                var idxList = new ArrayList<IdxSql>();
                try (ResultSet rs = st.executeQuery(
                        "SELECT name, sql, tbl_name FROM sqlite_master "
                        + "WHERE type IN ('index','trigger') AND sql IS NOT NULL")) {
                    while (rs.next()) {
                        idxList.add(new IdxSql(rs.getString(1), rs.getString(3), rs.getString(2)));
                    }
                }
                for (IdxSql idx : idxList) {
                    String target = PUBLIC.contains(idx.tbl()) ? "mkt"
                        : USER.contains(idx.tbl()) ? "usr" : null;
                    if (target == null) continue;
                    String q = idx.sql().replaceFirst(
                        "(?i)(CREATE (?:UNIQUE )?(?:INDEX|TRIGGER) )", "$1" + target + ".");
                    q = q.replaceFirst("(?i)(\\bON |\\bBEFORE INSERT ON |\\bAFTER INSERT ON |\\bUPDATE OF )\"?"
                        + idx.tbl() + "\"?", "$1" + target + ".\"" + idx.tbl() + "\"");
                    try (Statement cx = old.createStatement()) {
                        cx.execute(q);
                    } catch (Exception e) {
                        LOG.warn("拆库跳过 {}: {}", idx.name(), e.getMessage());
                    }
                }

                // 行数校验
                for (String name : tables.keySet()) {
                    String target = PUBLIC.contains(name) ? "mkt"
                        : USER.contains(name) ? "usr" : "mkt";
                    try (Statement v = old.createStatement();
                         ResultSet before = v.executeQuery("SELECT COUNT(*) FROM main.\"" + name + "\"");
                         ResultSet after = v.executeQuery("SELECT COUNT(*) FROM " + target + ".\"" + name + "\"")) {
                        before.next(); after.next();
                        if (before.getLong(1) > 0 && before.getLong(1) != after.getLong(1)) {
                            throw new IllegalStateException("拆库校验失败 " + name
                                + ": old=" + before.getLong(1) + " new=" + after.getLong(1));
                        }
                    }
                }
            }
        }
        // 旧库整档留名（即备份）；清掉已 checkpoint 的空 sidecar
        Files.deleteIfExists(sqliteDir.resolve("harness.db-wal"));
        Files.deleteIfExists(sqliteDir.resolve("harness.db-shm"));
        Files.move(oldDb, sqliteDir.resolve("harness.db.pre-split.bak"));
        LOG.info("数据库拆库完成 — 旧库留档 harness.db.pre-split.bak（确认无误后可删）");
    }

    /**
     * 把建表 DDL 里的表名限定到目标库（支持普通表与 VIRTUAL TABLE）。
     * 2026-11-07 修复：旧实现只替换 CREATE 前缀——DDL 里的原始表名残留在后面
     * （实测 "CREATE TABLE mkt.\\"kline_daily\\"kline_daily" 语法错）。
     */
    static String qualify(String ddl, String target, String table) {
        String quotedName = java.util.regex.Pattern.quote(table);
        // 1. 先把原始表名换成 target 限定的表名（加 IF NOT EXISTS 保证幂等）
        return ddl.replaceFirst(
            "(?i)(CREATE (?:VIRTUAL )?TABLE )(?:IF NOT EXISTS )?(?:\")?" + quotedName + "(?:\")?",
            "$1IF NOT EXISTS " + target + ".\"" + table + "\"");
    }
}
