package com.jujin.harness.data.db;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.annotation.Inject;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * 多账户存储 — 账户、账户自选、采集全域（universe）、持仓与成交，全部落在
 * freeway.db（SQLite），沿 {@link KlineStore} 的 ensureTables 惯例。
 *
 * <p>语义拆分（原 WatchlistStore 单文件把两个概念混在一起）：
 * <ul>
 *   <li><b>universe</b> — 数据采集域，全市场同步（{@code MarketStockListService} 灌入，
 *       DataCollector/Bootstrap 消费）。系统级，与账户无关。</li>
 *   <li><b>account_watchlist</b> — 用户自选，按账户持有；诊断/batch/scheduler 的用户面。</li>
 * </ul>
 * 拆开顺带修复一个既有问题：bootstrap 全市场同步会把用户"自选"页面污染成 5533 只票。
 *
 * <p>金额列用 TEXT 存 BigDecimal（避免 REAL 漂移）；成交 = 插 trade + 全量重写该账户
 * holdings + 更新 cash，包在 {@link Database#transaction} 里（JSON 时代跨文件从无原子性）。
 * 旧 JSON（watchlist/cn.json、portfolio.json）一次性幂等迁移进 default 账户后改名 .bak。
 */
public final class AccountStore {

    private static final Logger LOG = LoggerFactory.getLogger(AccountStore.class);

    public static final String DEFAULT_ID = "local";
    public static final BigDecimal DEFAULT_INITIAL_CASH = new BigDecimal("1000000");

    private final Database marketDb;      // 公共域（universe）
    private final Database userDb;        // 用户域（accounts 注册表/遗留账号域表）
    private final Path appDir;
    private final AccountDbManager accountDbs;

    // ── 行实体（金额列 TEXT，边界处转 BigDecimal）─────────────

    /** accounts 行。cash 是可变余额，initialCash 用于 pnl 基准。 */
    public record Account(String id, String name, String investStyle,
                          BigDecimal cash, BigDecimal initialCash, String createdAt) {}

    /** 持仓分批（FIFO 按 id 序）。 */
    public record Lot(int id, String code, String name, int shares, BigDecimal costBasis) {}

    /** 成交行（decision 用 String —— Decision 枚举属 analyst 模块，data 不依赖）。 */
    public record TradeRow(String date, String code, String name, String decision,
                           int position, BigDecimal price, int shares,
                           BigDecimal fee, String reason) {}

    record AccountEntity(String id, String name, String investStyle,
                         String initialCash, String createdAt) {}

    record LotEntity(Integer id, String code, String name, Integer shares, String costBasis) {}

    record TradeEntity(String tradeDate, String code, String name, String decision,
                       Integer position, String price, Integer shares, String fee, String reason) {}

    @Inject
    public AccountStore(Database marketDb, @Inject("appDir") Path appDir,
                        AccountDbManager accountDbs, UserDatabases userDatabases) {
        this.marketDb = marketDb;
        this.userDb = userDatabases.registry();
        this.appDir = appDir;
        this.accountDbs = accountDbs;
        ensureTables();
        migrateFromJson();
        migrateToPerAccountDbs();
        ensureDefaultAccount();
    }

    /** 账号域连接（watchlist/holdings/trades/现金 — 文件即隔离）。 */
    private Database adb(String accountId) {
        return accountDbs.forAccount(norm(accountId));
    }

    /** 供关闭钩子：统一关闭账号库连接。 */
    public void closeAccountDbs() {
        accountDbs.closeAll();
    }

    // ═════════════════════════════════════════════════════════════
    // Schema
    // ═════════════════════════════════════════════════════════════

    private void ensureTables() {
        // 公共域（universe 采集域）在 marketDb
        marketDb.execute("""
            CREATE TABLE IF NOT EXISTS universe (
              code     TEXT PRIMARY KEY,
              added_at TEXT NOT NULL
            )""");
        // 注册表留在主库（"列出所有账户"是一次查询）；交易态在 accounts/{id}.db。
        // cash 随成交变动、必须与持仓同库保原子 —— 已移入账号库 account_state 表。
        userDb.execute("""
            CREATE TABLE IF NOT EXISTS accounts (
              id           TEXT PRIMARY KEY,
              name         TEXT NOT NULL,
              invest_style TEXT NOT NULL DEFAULT 'value',
              initial_cash TEXT NOT NULL,
              created_at   TEXT NOT NULL
            )""");
        // 旧部署：accounts 表带 cash 列 → 删除（值已随迁移进账号库）
        try {
            Boolean hasCash = userDb.query(
                "SELECT COUNT(*) AS n FROM pragma_table_info('accounts') WHERE name='cash'")
                .one(Row.class).map(r -> r.integer("n") > 0).orElse(false);
            if (hasCash) userDb.execute("ALTER TABLE accounts DROP COLUMN cash");
        } catch (Exception e) {
            LOG.debug("accounts.cash 列检查/删除跳过: {}", e.getMessage());
        }
        // 用户域（accounts 注册表 + 遗留账号域表——迁移读取用）在 userDb
        userDb.execute("""
            CREATE TABLE IF NOT EXISTS accounts (
              id           TEXT PRIMARY KEY,
              name         TEXT NOT NULL,
              invest_style TEXT NOT NULL DEFAULT 'value',
              initial_cash TEXT NOT NULL,
              created_at   TEXT NOT NULL
            )""");
        try {
            Boolean hasCash = userDb.query(
                "SELECT COUNT(*) AS n FROM pragma_table_info('accounts') WHERE name='cash'")
                .one(Row.class).map(r -> r.integer("n") > 0).orElse(false);
            if (hasCash) userDb.execute("ALTER TABLE accounts DROP COLUMN cash");
        } catch (Exception e) {
            LOG.debug("accounts.cash 列检查/删除跳过: {}", e.getMessage());
        }
        // 旧主库账号域表（若迁移未跑）保留结构供迁移读取；迁移完成后由迁移逻辑清行
        // （新部署为空表，无成本；不建则 migrateToPerAccountDbs 的读取会炸）
        userDb.execute("""
            CREATE TABLE IF NOT EXISTS account_watchlist (
              account_id TEXT NOT NULL,
              code       TEXT NOT NULL,
              added_at   TEXT NOT NULL,
              PRIMARY KEY (account_id, code)
            )""");
        userDb.execute("""
            CREATE TABLE IF NOT EXISTS portfolio_holdings (
              id         INTEGER PRIMARY KEY AUTOINCREMENT,
              account_id TEXT NOT NULL,
              code       TEXT NOT NULL,
              name       TEXT NOT NULL,
              shares     INTEGER NOT NULL,
              cost_basis TEXT NOT NULL,
              created_at TEXT NOT NULL
            )""");
        userDb.execute("""
            CREATE TABLE IF NOT EXISTS portfolio_trades (
              id         INTEGER PRIMARY KEY AUTOINCREMENT,
              account_id TEXT NOT NULL,
              trade_date TEXT NOT NULL,
              code       TEXT NOT NULL,
              name       TEXT NOT NULL,
              decision   TEXT NOT NULL,
              position   INTEGER NOT NULL,
              price      TEXT NOT NULL,
              shares     INTEGER NOT NULL,
              fee        TEXT NOT NULL,
              reason     TEXT NOT NULL DEFAULT '',
              created_at TEXT NOT NULL
            )""");
        LOG.info("AccountStore: 主库表初始化完成（账号域在 accounts/{id}.db）");
    }

    // ═════════════════════════════════════════════════════════════
    // 一次性迁移：旧 JSON → default 账户（幂等）
    // ═════════════════════════════════════════════════════════════

    /**
     * 旧 watchlist/{cn,hk}.json 与 portfolio.json → 库表。仅当 accounts 表为空时执行；
     * 成功后旧文件改名 {@code *.bak-migrated}（不删除，可人工核对）。
     * HK/US 遗留文件不迁移（A 股单市场后即死数据），仅改名归档。
     */
    void migrateFromJson() {
        Integer existing = count(userDb, "SELECT COUNT(*) AS n FROM accounts");
        if (existing != null && existing > 0) return;

        String now = Instant.now().toString();
        userDb.transaction(() -> {
            insertAccount(DEFAULT_ID, "默认账户", "value", DEFAULT_INITIAL_CASH, now);

            Path cnJson = appDir.resolve("store/watchlist/cn.json");
            Set<String> codes = readWatchlistJson(cnJson);
            if (!codes.isEmpty()) {
                watchlistAddTx(accountDbs.forAccount(DEFAULT_ID), codes);
                for (String c : codes) marketDb.execute(
                    "INSERT OR IGNORE INTO universe(code, added_at) VALUES(?,?)", c, now);
                renameMigrated(cnJson);
                LOG.info("Migrated {} watchlist codes from {} to default account",
                    codes.size(), cnJson.getFileName());
            }
            // HK/US 遗留：归档不迁移
            for (String legacy : new String[]{"hk.json", "us.json"}) {
                Path p = appDir.resolve("store/watchlist/" + legacy);
                if (Files.exists(p)) renameMigrated(p);
            }

            Path portfolioJson = appDir.resolve("portfolio.json");
            if (Files.exists(portfolioJson)) {
                migratePortfolioJson(DEFAULT_ID, portfolioJson, now);
                renameMigrated(portfolioJson);
            }
        });
    }

    private Set<String> readWatchlistJson(Path file) {
        if (!Files.exists(file)) return Set.of();
        try {
            JsonObject obj = JsonUtils.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            JsonArray arr = obj.getArray("stocks");
            var out = new LinkedHashSet<String>();
            if (arr != null) for (int i = 0; i < arr.size(); i++) {
                String c = arr.getString(i);
                if (c != null && !c.isBlank()) out.add(c);
            }
            return out;
        } catch (Exception e) {
            LOG.warn("Failed to read {}: {}", file, e.getMessage());
            return Set.of();
        }
    }

    private void migratePortfolioJson(String accountId, Path file, String now) {
        try {
            JsonObject obj = JsonUtils.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            Database adb = accountDbs.forAccount(accountId);
            if (obj.getString("cash") != null)
                adb.execute("INSERT OR REPLACE INTO account_state(key, value) VALUES('cash', ?)",
                    obj.getString("cash"));
            JsonArray trades = obj.getArray("trades");
            if (trades != null) for (int i = 0; i < trades.size(); i++) {
                JsonObject t = trades.getObject(i);
                adb.execute(
                    "INSERT INTO portfolio_trades(trade_date, code, name, decision, "
                    + "position, price, shares, fee, reason, created_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    t.getString("date"), t.getString("code"), t.getString("name"),
                    t.getString("decision"), t.getInt("position"), t.getString("price"),
                    t.getInt("shares"), t.getString("fee"), t.getString("reason"), now);
            }
            JsonArray holdings = obj.getArray("holdings");
            if (holdings != null) for (int i = 0; i < holdings.size(); i++) {
                JsonObject h = holdings.getObject(i);
                adb.execute(
                    "INSERT INTO portfolio_holdings(code, name, shares, cost_basis, created_at) "
                    + "VALUES(?,?,?,?,?)",
                    h.getString("code"), h.getString("name"),
                    h.getInt("shares"), h.getString("costBasis"), now);
            }
            LOG.info("Migrated portfolio.json into account {}", accountId);
        } catch (Exception e) {
            LOG.warn("Failed to migrate {}: {}", file, e.getMessage());
        }
    }

    private void renameMigrated(Path file) {
        try {
            Files.move(file, file.resolveSibling(file.getFileName() + ".bak-migrated"));
        } catch (Exception e) {
            LOG.warn("Failed to archive {}: {}", file, e.getMessage());
        }
    }

    // ═════════════════════════════════════════════════════════════
    // 账户 CRUD
    // ═════════════════════════════════════════════════════════════

    /** 确保 default 账户存在（首次启动种子）。 */
    /**
     * 一次性迁移：主库里的账号域行（watchlist/holdings/trades/cash）→ accounts/{id}.db。
     * cindy 纪律：迁移前 `VACUUM INTO` 物理备份（失败可整文件回滚）；逐账号"写入→行数校验→
     * 删主库行"；全部成功后主库旧表仅留空壳（结构保留，幂等重跑无害）。
     */
    void migrateToPerAccountDbs() {
        var ids = new ArrayList<String>();
        for (AccountEntity e : userDb.query("SELECT id FROM accounts").list(AccountEntity.class))
            ids.add(e.id());
        boolean need = false;
        for (String id : ids) {
            if (!accountDbs.exists(id) && hasAccountRows(id)) { need = true; break; }
        }
        if (!need) return;

        // 物理备份（VACUUM INTO = 一致性快照，WAL 内容含在内）
        Path backup = appDir.resolve("store/sqlite/harness.db.bak-account-split");
        if (!Files.exists(backup)) {
            try {
                userDb.execute("VACUUM INTO ?", backup.toString());
                LOG.info("账号分库迁移前备份: {}", backup);
            } catch (Exception e) {
                LOG.warn("备份失败（继续迁移，风险自负）: {}", e.getMessage());
            }
        }

        for (String id : ids) {
            if (accountDbs.exists(id) || !hasAccountRows(id)) continue;
            String aid = AccountDbManager.safeId(id);
            Database adb = accountDbs.forAccount(id);
            BigDecimal cash = readLegacyCash(id);
            List<Lot> lots = readLegacyHoldings(id);
            List<TradeRow> trades = readLegacyTrades(id, 10_000);
            Set<String> watch = readLegacyWatchlist(id);
            String now = Instant.now().toString();
            adb.transaction(() -> {
                adb.execute("INSERT OR REPLACE INTO account_state(key, value) VALUES('cash', ?)",
                    cash != null ? cash.toPlainString() : "0");
                for (String c : watch)
                    adb.execute("INSERT OR IGNORE INTO account_watchlist(code, added_at) VALUES(?,?)",
                        c, now);
                for (Lot lot : lots)
                    adb.execute(
                        "INSERT INTO portfolio_holdings(code, name, shares, cost_basis, created_at) "
                        + "VALUES(?,?,?,?,?)",
                        lot.code(), lot.name(), lot.shares(), lot.costBasis().toPlainString(), now);
                for (TradeRow t : trades)
                    adb.execute(
                        "INSERT INTO portfolio_trades(trade_date, code, name, decision, "
                        + "position, price, shares, fee, reason, created_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
                        t.date(), t.code(), t.name(), t.decision(), t.position(),
                        t.price().toPlainString(), t.shares(), t.fee().toPlainString(),
                        t.reason(), now);
            });
            Integer watchN = adb.query("SELECT COUNT(*) AS n FROM account_watchlist")
                .one(Row.class).map(r -> r.integer("n")).orElse(0);
            Integer lotN = adb.query("SELECT COUNT(*) AS n FROM portfolio_holdings")
                .one(Row.class).map(r -> r.integer("n")).orElse(0);
            Integer tradeN = adb.query("SELECT COUNT(*) AS n FROM portfolio_trades")
                .one(Row.class).map(r -> r.integer("n")).orElse(0);
            if (watchN != watch.size() || lotN != lots.size() || tradeN != trades.size()) {
                throw new IllegalStateException("账号库迁移校验失败 " + id
                    + "（watch=" + watchN + "/" + watch.size()
                    + " lots=" + lotN + "/" + lots.size()
                    + " trades=" + tradeN + "/" + trades.size() + "）— 主库行未删除，可重试");
            }
            userDb.transaction(() -> {
                userDb.execute("DELETE FROM account_watchlist WHERE account_id = ?", aid);
                userDb.execute("DELETE FROM portfolio_holdings WHERE account_id = ?", aid);
                userDb.execute("DELETE FROM portfolio_trades WHERE account_id = ?", aid);
            });
            LOG.info("账号分库迁移完成: {}（watch={} lots={} trades={} cash={}）→ accounts/{}.db",
                id, watch.size(), lots.size(), trades.size(), cash, aid);
        }
    }

    private boolean hasAccountRows(String id) {
        String aid = AccountDbManager.safeId(id);
        Integer n = userDb.query(
                "SELECT (SELECT COUNT(*) FROM account_watchlist WHERE account_id = ?)"
                + " + (SELECT COUNT(*) FROM portfolio_holdings WHERE account_id = ?)"
                + " + (SELECT COUNT(*) FROM portfolio_trades WHERE account_id = ?) AS n",
                aid, aid, aid).one(Row.class).map(r -> r.integer("n")).orElse(0);
        return n != null && n > 0;
    }

    private BigDecimal readLegacyCash(String id) {
        // 旧 accounts.cash 列已 DROP——迁移回退初始资金（默认账户百万，与历史值一致）
        Account a = account(id);
        return a != null ? a.initialCash() : BigDecimal.ZERO;
    }

    private Set<String> readLegacyWatchlist(String id) {
        var out = new LinkedHashSet<String>();
        for (Row r : userDb.query("SELECT code FROM account_watchlist WHERE account_id = ? ORDER BY added_at",
                AccountDbManager.safeId(id)).list(Row.class))
            out.add(r.string("code"));
        return out;
    }

    private List<Lot> readLegacyHoldings(String id) {
        List<Lot> out = new ArrayList<>();
        for (LotEntity e : userDb.query(
                "SELECT id, code, name, shares, cost_basis FROM portfolio_holdings WHERE account_id = ? ORDER BY id",
                AccountDbManager.safeId(id)).list(LotEntity.class))
            out.add(new Lot(e.id(), e.code(), e.name(), e.shares(), new BigDecimal(e.costBasis())));
        return out;
    }

    private List<TradeRow> readLegacyTrades(String id, int limit) {
        List<TradeRow> out = new ArrayList<>();
        for (TradeEntity e : userDb.query(
                "SELECT trade_date, code, name, decision, position, price, shares, fee, reason "
                + "FROM portfolio_trades WHERE account_id = ? ORDER BY id LIMIT ?",
                AccountDbManager.safeId(id), limit).list(TradeEntity.class))
            out.add(new TradeRow(e.tradeDate(), e.code(), e.name(), e.decision(),
                e.position(), new BigDecimal(e.price()), e.shares(),
                new BigDecimal(e.fee()), e.reason()));
        return out;
    }

    private void ensureDefaultAccount() {
        // 2026-11-07: DEFAULT_ID "default"→"local"——registry 里旧 id 行改名（首次）
        userDb.execute("UPDATE accounts SET id = 'local' WHERE id = 'default' "
            + "AND NOT EXISTS (SELECT 1 FROM accounts WHERE id = 'local')");
        Integer n = count(userDb, "SELECT COUNT(*) AS n FROM accounts");
        if (n == null || n == 0)
            insertAccount(DEFAULT_ID, "默认账户", "value", DEFAULT_INITIAL_CASH,
                Instant.now().toString());
    }

    private void insertAccount(String id, String name, String style, BigDecimal initialCash, String now) {
        userDb.execute(
            "INSERT OR IGNORE INTO accounts(id, name, invest_style, initial_cash, created_at) "
            + "VALUES(?,?,?,?,?)",
            id, name, style, initialCash.toPlainString(), now);
        // cash 落账号库（与持仓同库——recordTradeTx 原子性依赖）
        Database adb = accountDbs.forAccount(id);
        adb.execute("INSERT OR REPLACE INTO account_state(key, value) VALUES('cash', ?)",
            initialCash.toPlainString());
    }

    /** 创建账户。id 由 slug(name) 派生，冲突时加字母后缀。 */
    public Account createAccount(String name, String investStyle, BigDecimal initialCash) {
        String base = slug(name);
        String id = base;
        int attempt = 0;
        while (account(id) != null) {
            id = base + "-" + (char) ('a' + (attempt++ % 26));
            if (attempt > 26) throw new IllegalStateException("Cannot derive unique account id for " + name);
        }
        insertAccount(id, name, investStyle != null && !investStyle.isBlank() ? investStyle : "value",
            initialCash != null && initialCash.signum() > 0 ? initialCash : DEFAULT_INITIAL_CASH,
            Instant.now().toString());
        return account(id);
    }

    public List<Account> accounts() {
        List<Account> out = new ArrayList<>();
        for (AccountEntity e : userDb.query("SELECT * FROM accounts ORDER BY created_at")
                .list(AccountEntity.class))
            out.add(assemble(e));
        return out;
    }

    public Account account(String id) {
        String aid = id == null || id.isBlank() ? DEFAULT_ID : id;
        AccountEntity e = userDb.query("SELECT * FROM accounts WHERE id = ?", aid)
            .one(AccountEntity.class).orElse(null);
        return e == null ? null : assemble(e);
    }

    /** 注册表行 + 账号库现金 → Account（cash 在账号库 account_state）。 */
    private Account assemble(AccountEntity e) {
        BigDecimal cash = new BigDecimal(e.initialCash());
        try {
            Database adb = accountDbs.forAccount(e.id());
            var row = adb.query("SELECT value FROM account_state WHERE key = 'cash'")
                .one(Row.class).orElse(null);
            if (row != null && row.string("value") != null)
                cash = new BigDecimal(row.string("value"));
        } catch (Exception ex) {
            LOG.warn("读取账号 {} 现金失败（回退初始资金）: {}", e.id(), ex.getMessage());
        }
        return new Account(e.id(), e.name(), e.investStyle(), cash,
            new BigDecimal(e.initialCash()), e.createdAt());
    }

    /** 更新名称/风格。cash 不在此改（只随成交变动），初始资金不变（pnl 基准）。 */
    public void updateAccount(String id, String name, String investStyle) {
        userDb.execute("UPDATE accounts SET name = COALESCE(?, name), invest_style = COALESCE(?, invest_style) WHERE id = ?",
            name, investStyle, norm(id));
    }

    /** 删除账户。有持仓时拒绝（资金安全优先于便利）。删注册行 + 关闭并删除账号库文件。 */
    public void deleteAccount(String id) {
        String aid = norm(id);
        Integer lots = adb(aid).query("SELECT COUNT(*) AS n FROM portfolio_holdings")
            .one(Row.class).map(r -> r.integer("n")).orElse(0);
        if (lots != null && lots > 0)
            throw new IllegalStateException("Account " + id + " still holds " + lots
                + " lot(s); clear positions first");
        userDb.execute("DELETE FROM accounts WHERE id = ?", aid);
        accountDbs.deleteAccountDb(aid);   // 先 close 再 delete 文件（EBUSY 教训）
    }

    private static String slug(String name) {
        String s = name == null ? "" : name.strip().toLowerCase()
            .replaceAll("[^a-z0-9\\u4e00-\\u9fff]+", "-")
            .replaceAll("^-+|-+$", "");
        return s.isEmpty() ? "acct" : s.substring(0, Math.min(s.length(), 32));
    }

    // ═════════════════════════════════════════════════════════════
    // 采集全域（universe）— 系统级，与账户无关
    // ═════════════════════════════════════════════════════════════

    /** 采集域：全市场同步（bootstrap）与采集器的唯一来源。 */
    public Set<String> universe() {
        var out = new LinkedHashSet<String>();
        for (Row r : marketDb.query("SELECT code FROM universe").list(Row.class))
            out.add(r.string("code"));
        return out;
    }

    public void universeAdd(Collection<String> codes) {
        String now = Instant.now().toString();
        marketDb.transaction(() -> {
            for (String c : codes)
                marketDb.execute("INSERT OR IGNORE INTO universe(code, added_at) VALUES(?,?)", c, now);
        });
    }

    // ═════════════════════════════════════════════════════════════
    // 账户自选
    // ═════════════════════════════════════════════════════════════

    public Set<String> watchlist(String accountId) {
        var out = new LinkedHashSet<String>();
        for (Row r : adb(accountId)
                .query("SELECT code FROM account_watchlist ORDER BY added_at").list(Row.class))
            out.add(r.string("code"));
        return out;
    }

    public void watchlistAdd(String accountId, Collection<String> codes) {
        Database adb = adb(accountId);
        adb.transaction(() -> watchlistAddTx(adb, codes));
    }

    private void watchlistAddTx(Database adb, Collection<String> codes) {
        String now = Instant.now().toString();
        for (String c : codes)
            adb.execute("INSERT OR IGNORE INTO account_watchlist(code, added_at) VALUES(?,?)",
                c, now);
    }

    public void watchlistRemove(String accountId, Collection<String> codes) {
        Database adb = adb(accountId);
        adb.transaction(() -> {
            for (String c : codes)
                adb.execute("DELETE FROM account_watchlist WHERE code = ?", c);
        });
    }

    /** 全量替换账户自选（原 WatchlistSave 语义；空集合 = 显式清空）。 */
    public void watchlistReplace(String accountId, Collection<String> codes) {
        Database adb = adb(accountId);
        adb.transaction(() -> {
            adb.execute("DELETE FROM account_watchlist");
            watchlistAddTx(adb, codes);
        });
    }

    // ═════════════════════════════════════════════════════════════
    // 持仓 / 成交 / 现金
    // ═════════════════════════════════════════════════════════════

    /** 该账户全部持仓分批，FIFO 按 id 序。 */
    public List<Lot> holdings(String accountId) {
        List<Lot> out = new ArrayList<>();
        for (LotEntity e : adb(accountId).query(
                "SELECT id, code, name, shares, cost_basis FROM portfolio_holdings ORDER BY id")
                .list(LotEntity.class))
            out.add(new Lot(e.id(), e.code(), e.name(), e.shares(), new BigDecimal(e.costBasis())));
        return out;
    }

    public List<TradeRow> trades(String accountId, int limit) {
        List<TradeRow> out = new ArrayList<>();
        for (TradeEntity e : adb(accountId).query(
                "SELECT trade_date, code, name, decision, position, price, shares, fee, reason "
                + "FROM portfolio_trades ORDER BY id DESC LIMIT ?",
                limit).list(TradeEntity.class))
            out.add(new TradeRow(e.tradeDate(), e.code(), e.name(), e.decision(),
                e.position(), new BigDecimal(e.price()), e.shares(),
                new BigDecimal(e.fee()), e.reason()));
        return out;
    }

    public BigDecimal cashOf(String accountId) {
        Account a = account(accountId);
        return a != null ? a.cash() : BigDecimal.ZERO;
    }

    /**
     * 一次成交的原子落库：追加成交行 + 全量重写该账户持仓 + 更新现金。
     * 全量重写持有分批（数量级为几十行）换实现简单与 FIFO 保序。
     */
    public void recordTradeTx(String accountId, TradeRow trade, List<Lot> allLotsAfter, BigDecimal newCash) {
        Database adb = adb(accountId);
        String now = Instant.now().toString();
        // 单账号库内事务 —— trade+holdings+cash 原子性由同文件保证
        adb.transaction(() -> {
            adb.execute(
                "INSERT INTO portfolio_trades(trade_date, code, name, decision, "
                + "position, price, shares, fee, reason, created_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
                trade.date(), trade.code(), trade.name(), trade.decision(),
                trade.position(), trade.price().toPlainString(), trade.shares(),
                trade.fee().toPlainString(), trade.reason(), now);
            adb.execute("DELETE FROM portfolio_holdings");
            for (Lot lot : allLotsAfter)
                adb.execute(
                    "INSERT INTO portfolio_holdings(code, name, shares, cost_basis, created_at) "
                    + "VALUES(?,?,?,?,?)",
                    lot.code(), lot.name(), lot.shares(), lot.costBasis().toPlainString(), now);
            adb.execute("INSERT OR REPLACE INTO account_state(key, value) VALUES('cash', ?)",
                newCash.toPlainString());
        });
    }

    // ── helpers ────────────────────────────────────────────────

    private Integer count(Database d, String sql) {
        return d.query(sql).one(Row.class).map(r -> r.integer("n")).orElse(0);
    }

    private static String norm(String accountId) {
        return accountId == null || accountId.isBlank() ? DEFAULT_ID : accountId;
    }
}
