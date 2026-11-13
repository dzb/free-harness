package com.jujin.harness.market.migration;

import com.jujin.harness.market.store.AccountDbManager;
import com.jujin.harness.market.store.BacktestRunStore;
import com.jujin.harness.market.store.InvalidationTracker;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.freeway.db.Row;
import com.jujin.harness.market.DataLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * registry.db 吸收迁移（2026-11-07：取消注册表）— 一次性、幂等。
 *
 * <p>分发规则（所有权判据）：
 * <ul>
 *   <li><b>accounts 行</b> → 各账号库 {@code accounts/{id}.db} 的 account_info 表
 *       （文件即账号，目录扫描即注册表）</li>
 *   <li><b>遗留账号域行</b>（account_watchlist/portfolio_holdings/portfolio_trades，
 *       2026-11-07 上午拆库时的中转）→ 各账号库（带原始 id，INSERT OR REPLACE 幂等）</li>
 *   <li><b>backtest_runs / invalidation_tickets</b> → experiments.db（agent 级实验闭环，
 *       跨 OS 用户共享）</li>
 *   <li><b>diagnosis_fts</b> → 不迁移（派生索引，JSONL 是真源，首次搜索自动重建）</li>
 * </ul>
 *
 * <p>cindy 纪律：迁移前 {@code VACUUM INTO} 一致性快照（失败即中止，下次启动重试）；
 * 逐表"写入 → 行数校验 → 删源行"；全部成功后删除 registry.db（快照即留档）。
 * 任何一步失败原样保留 registry.db，下次启动重跑（INSERT OR REPLACE 幂等）。
 */
public final class RegistryAbsorbMigration {

    private static final Logger LOG = LoggerFactory.getLogger(RegistryAbsorbMigration.class);

    private RegistryAbsorbMigration() {}

    /** AgentApp 入口：users/registry.db → 账号库 + experiments.db。 */
    public static void run() {
        Path userDb = DataLayout.userDb();
        if (!Files.isRegularFile(userDb)) {
            // 旧路径（拆库时代 store/sqlite/registry.db）首次迁移
            Path oldLayout = DataLayout.sqliteDir().resolve("registry.db");
            if (!Files.isRegularFile(oldLayout)) return;
            if (Files.isRegularFile(userDb.resolveSibling(
                    userDb.getFileName() + ".absorbed.bak"))) {
                // 吸收已完成（有快照）但旧路径文件还在 = 陈旧副本——归档不吸收，
                // 否则旧行会复活吸收之后删除的账号
                try {
                    Files.move(oldLayout, oldLayout.resolveSibling(
                        oldLayout.getFileName() + ".stale.bak"));
                    Files.deleteIfExists(oldLayout.resolveSibling(oldLayout.getFileName() + "-wal"));
                    Files.deleteIfExists(oldLayout.resolveSibling(oldLayout.getFileName() + "-shm"));
                    LOG.info("旧路径 registry.db 为吸收后陈旧副本，已归档不吸收");
                } catch (Exception e) {
                    LOG.warn("陈旧 registry.db 归档失败（不影响功能）: {}", e.getMessage());
                }
                return;
            }
            DataLayout.migrateFile(oldLayout, userDb);
        }
        run(userDb, new AccountDbManager(DataLayout.accountsDir()), DataLayout.experimentsDb());
    }

    /**
     * @param registryDb    旧注册库文件（不存在即 no-op）
     * @param accounts      账号库管理器（迁移后由调用方决定 close 时机；AgentApp 场景
     *                      本方法结束前会 closeAll，容器内实例随后按需重开）
     * @param experimentsDb 实验库目标文件
     */
    public static void run(Path registryDb, AccountDbManager accounts, Path experimentsDb) {
        if (!Files.isRegularFile(registryDb)) return;
        LOG.info("registry.db 吸收迁移开始: {}", registryDb);

        try (Database reg = Database.create(PoolConfig.defaults(
                DataLayout.sqliteUrl(registryDb), "sa", ""))) {
            // 一致性快照（含 WAL 内容）；备份失败 = 无法回滚 = 中止（下次启动重试）
            Path bak = registryDb.resolveSibling(
                registryDb.getFileName() + ".absorbed.bak");
            if (!Files.exists(bak)) {
                try {
                    reg.execute("VACUUM INTO ?", bak.toString());
                    LOG.info("registry.db 吸收前备份: {}", bak);
                } catch (Exception e) {
                    throw new IllegalStateException(
                        "registry.db 备份失败，中止吸收迁移（原样保留，下次启动重试）: " + e.getMessage(), e);
                }
            } else {
                LOG.info("registry.db 已有吸收前备份，沿用: {}", bak);
            }

            Set<String> tables = tablesOf(reg);
            boolean moved = false;

            // 1. accounts 行 → account_info
            if (tables.contains("accounts")) {
                for (Row r : reg.query(
                        "SELECT id, name, invest_style, initial_cash, created_at FROM accounts")
                        .list(Row.class)) {
                    String id = r.asString("id");
                    // 上一版曾把 default 改名 local——吸收时归位 default
                    if ("local".equals(id) && !hasRow(reg, "accounts", "default")) id = "default";
                    Database adb = accounts.forAccount(id);
                    adb.execute("INSERT OR REPLACE INTO account_info"
                            + "(id, name, invest_style, initial_cash, created_at) VALUES(?,?,?,?,?)",
                        id, r.asString("name"), r.asString("invest_style"),
                        r.asString("initial_cash"), r.asString("created_at"));
                    adb.execute("INSERT OR IGNORE INTO account_state(key, value) VALUES('cash', ?)",
                        r.asString("initial_cash"));
                    moved = true;
                }
                Integer n = reg.query("SELECT COUNT(*) AS n FROM accounts")
                    .one(Row.class).map(x -> x.asInt("n")).orElse(0);
                LOG.info("registry 吸收: accounts {} 行 → 账号库 account_info", n);
            }

            // 2. 遗留账号域行 → 账号库（带原始 id，幂等）
            boolean legacyMoved = false;
            legacyMoved |= absorbLegacyWatchlist(reg, accounts, tables);
            legacyMoved |= absorbLegacyHoldings(reg, accounts, tables);
            legacyMoved |= absorbLegacyTrades(reg, accounts, tables);
            moved |= legacyMoved;

            // 3. backtest_runs / invalidation_tickets → experiments.db
            boolean expMoved = false;
            if (tables.contains("backtest_runs") || tables.contains("invalidation_tickets")) {
                try (Database exp = Database.create(PoolConfig.defaults(
                        DataLayout.sqliteUrl(experimentsDb), "sa", ""))) {
                    new BacktestRunStore(exp);          // ensureTable（构造即建表）
                    new InvalidationTracker(exp);
                    if (tables.contains("backtest_runs")) {
                        expMoved |= copyBacktestRuns(reg, exp);
                    }
                    if (tables.contains("invalidation_tickets")) {
                        expMoved |= copyInvalidationTickets(reg, exp);
                    }
                }
                moved |= expMoved;
            }

            if (tables.contains("diagnosis_fts")) {
                LOG.info("registry 吸收: diagnosis_fts 不迁移（派生索引，JSONL 为真源，首次搜索自动重建）");
            }

            if (!moved) {
                LOG.info("registry.db 无需吸收的行（空注册表/已吸收），仅归档");
            }

            // 4. 收尾：关账号库连接 → 删 registry.db（快照即留档）
            accounts.closeAll();
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(
                "registry.db 吸收迁移失败（原样保留，下次启动重试）: " + e.getMessage(), e);
        }
        try {
            Files.deleteIfExists(registryDb);
            Files.deleteIfExists(registryDb.resolveSibling(registryDb.getFileName() + "-wal"));
            Files.deleteIfExists(registryDb.resolveSibling(registryDb.getFileName() + "-shm"));
            LOG.info("registry.db 吸收完成 — 快照留档 {}.absorbed.bak（确认无误后可删）",
                registryDb.getFileName());
        } catch (Exception e) {
            throw new IllegalStateException("registry.db 归档删除失败: " + e.getMessage(), e);
        }
    }

    // ── 遗留账号域行 ──────────────────────────────────────────

    private static boolean absorbLegacyWatchlist(Database reg, AccountDbManager accounts, Set<String> tables) {
        if (!tables.contains("account_watchlist")) return false;
        boolean any = false;
        for (String aid : distinctIds(reg, "account_watchlist")) {
            Database adb = accounts.forAccount(aid);
            int n = 0;
            for (Row r : reg.query("SELECT code, added_at FROM account_watchlist WHERE account_id = ?", aid)
                    .list(Row.class)) {
                adb.execute("INSERT OR IGNORE INTO account_watchlist(code, added_at) VALUES(?,?)",
                    r.asString("code"), r.asString("added_at"));
                n++;
            }
            Integer copied = adb.query("SELECT COUNT(*) AS n FROM account_watchlist")
                .one(Row.class).map(x -> x.asInt("n")).orElse(0);
            if (copied < n) throw new IllegalStateException(
                "自选迁移校验失败 " + aid + ": src=" + n + " dst=" + copied);
            reg.execute("DELETE FROM account_watchlist WHERE account_id = ?", aid);
            any = true;
            LOG.info("registry 吸收: {} 自选 {} 行 → accounts/{}.db", aid, n, aid);
        }
        return any;
    }

    private static boolean absorbLegacyHoldings(Database reg, AccountDbManager accounts, Set<String> tables) {
        if (!tables.contains("portfolio_holdings")) return false;
        boolean any = false;
        for (String aid : distinctIds(reg, "portfolio_holdings")) {
            Database adb = accounts.forAccount(aid);
            int n = 0;
            for (Row r : reg.query("SELECT id, code, name, shares, cost_basis, created_at "
                    + "FROM portfolio_holdings WHERE account_id = ? ORDER BY id", aid).list(Row.class)) {
                adb.execute("INSERT OR REPLACE INTO portfolio_holdings"
                        + "(id, code, name, shares, cost_basis, created_at) VALUES(?,?,?,?,?,?)",
                    r.asInt("id"), r.asString("code"), r.asString("name"), r.asInt("shares"),
                    r.asString("cost_basis"), r.asString("created_at"));
                n++;
            }
            Integer copied = countAll(adb, "portfolio_holdings");
            if (copied < n) throw new IllegalStateException(
                "持仓迁移校验失败 " + aid + ": src=" + n + " dst=" + copied);
            reg.execute("DELETE FROM portfolio_holdings WHERE account_id = ?", aid);
            any = true;
            LOG.info("registry 吸收: {} 持仓 {} 行 → accounts/{}.db", aid, n, aid);
        }
        return any;
    }

    private static boolean absorbLegacyTrades(Database reg, AccountDbManager accounts, Set<String> tables) {
        if (!tables.contains("portfolio_trades")) return false;
        boolean any = false;
        for (String aid : distinctIds(reg, "portfolio_trades")) {
            Database adb = accounts.forAccount(aid);
            int n = 0;
            for (Row r : reg.query("SELECT id, trade_date, code, name, decision, position, price, "
                    + "shares, fee, reason, created_at FROM portfolio_trades WHERE account_id = ? ORDER BY id",
                    aid).list(Row.class)) {
                adb.execute("INSERT OR REPLACE INTO portfolio_trades"
                        + "(id, trade_date, code, name, decision, position, price, shares, fee, reason, created_at) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    r.asInt("id"), r.asString("trade_date"), r.asString("code"), r.asString("name"),
                    r.asString("decision"), r.asInt("position"), r.asString("price"), r.asInt("shares"),
                    r.asString("fee"), r.asString("reason"), r.asString("created_at"));
                n++;
            }
            Integer copied = countAll(adb, "portfolio_trades");
            if (copied < n) throw new IllegalStateException(
                "成交迁移校验失败 " + aid + ": src=" + n + " dst=" + copied);
            reg.execute("DELETE FROM portfolio_trades WHERE account_id = ?", aid);
            any = true;
            LOG.info("registry 吸收: {} 成交 {} 行 → accounts/{}.db", aid, n, aid);
        }
        return any;
    }

    /** 账号库无 account_id 列（文件即隔离）——校验时直接数全表。 */
    private static Integer countAll(Database adb, String table) {
        return adb.query("SELECT COUNT(*) AS n FROM " + table)
            .one(Row.class).map(x -> x.asInt("n")).orElse(0);
    }

    // ── 实验库行 ──────────────────────────────────────────────

    private static boolean copyBacktestRuns(Database reg, Database exp) {
        int n = 0;
        for (Row r : reg.query("SELECT * FROM backtest_runs").list(Row.class)) {
            exp.execute("""
                INSERT OR REPLACE INTO backtest_runs
                  (id, strategy_id, start_date, end_date, capital, status,
                   submitted_at, finished_at, total_return, max_drawdown, sharpe,
                   win_rate, trades, result_file, error)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                r.asString("id"), r.asString("strategy_id"), r.asString("start_date"),
                r.asString("end_date"), r.asString("capital"), r.asString("status"),
                r.asString("submitted_at"), r.asString("finished_at"),
                r.asString("total_return"), r.asString("max_drawdown"), r.asString("sharpe"),
                r.asString("win_rate"), r.asInt("trades"),
                r.asString("result_file"), r.asString("error"));
            n++;
        }
        Integer dst = exp.query("SELECT COUNT(*) AS n FROM backtest_runs")
            .one(Row.class).map(x -> x.asInt("n")).orElse(0);
        if (dst < n) throw new IllegalStateException("backtest_runs 迁移校验失败: src=" + n + " dst=" + dst);
        LOG.info("registry 吸收: backtest_runs {} 行 → experiments.db", n);
        return n > 0;
    }

    private static boolean copyInvalidationTickets(Database reg, Database exp) {
        int n = 0;
        for (Row r : reg.query("SELECT * FROM invalidation_tickets").list(Row.class)) {
            exp.execute("""
                INSERT OR REPLACE INTO invalidation_tickets
                  (id, code, name, invest_style, decision, confidence, invalidation,
                   condition_type, price_level, direction, created_at, due_date, verdict, note)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                r.asInt("id"), r.asString("code"), r.asString("name"), r.asString("invest_style"),
                r.asString("decision"), r.asInt("confidence"), r.asString("invalidation"),
                r.asString("condition_type"), r.asString("price_level"), r.asString("direction"),
                r.asString("created_at"), r.asString("due_date"), r.asString("verdict"), r.asString("note"));
            n++;
        }
        Integer dst = exp.query("SELECT COUNT(*) AS n FROM invalidation_tickets")
            .one(Row.class).map(x -> x.asInt("n")).orElse(0);
        if (dst < n) throw new IllegalStateException(
            "invalidation_tickets 迁移校验失败: src=" + n + " dst=" + dst);
        LOG.info("registry 吸收: invalidation_tickets {} 行 → experiments.db", n);
        return n > 0;
    }

    // ── helpers ───────────────────────────────────────────────

    private static Set<String> tablesOf(Database db) {
        var out = new HashSet<String>();
        for (Row r : db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'")
                .list(Row.class))
            out.add(r.asString("name"));
        return out;
    }

    private static boolean hasRow(Database db, String table, String id) {
        return db.query("SELECT COUNT(*) AS n FROM " + table + " WHERE id = ?", id)
            .one(Row.class).map(r -> r.asInt("n") > 0).orElse(false);
    }

    private static Set<String> distinctIds(Database db, String table) {
        var out = new LinkedHashSet<String>();
        for (Row r : db.query("SELECT DISTINCT account_id FROM " + table).list(Row.class))
            out.add(r.asString("account_id"));
        return out;
    }
}
