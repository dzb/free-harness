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

    public static final String DEFAULT_ID = "default";
    public static final BigDecimal DEFAULT_INITIAL_CASH = new BigDecimal("1000000");

    private final Database db;
    private final Path appDir;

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
                         String cash, String initialCash, String createdAt) {}

    record LotEntity(Integer id, String code, String name, Integer shares, String costBasis) {}

    record TradeEntity(String tradeDate, String code, String name, String decision,
                       Integer position, String price, Integer shares, String fee, String reason) {}

    @Inject
    public AccountStore(Database db, @Inject("appDir") Path appDir) {
        this.db = db;
        this.appDir = appDir;
        ensureTables();
        migrateFromJson();
        ensureDefaultAccount();
    }

    // ═════════════════════════════════════════════════════════════
    // Schema
    // ═════════════════════════════════════════════════════════════

    private void ensureTables() {
        db.execute("""
            CREATE TABLE IF NOT EXISTS universe (
              code     TEXT PRIMARY KEY,
              added_at TEXT NOT NULL
            )""");
        db.execute("""
            CREATE TABLE IF NOT EXISTS accounts (
              id           TEXT PRIMARY KEY,
              name         TEXT NOT NULL,
              invest_style TEXT NOT NULL DEFAULT 'value',
              cash         TEXT NOT NULL,
              initial_cash TEXT NOT NULL,
              created_at   TEXT NOT NULL
            )""");
        db.execute("""
            CREATE TABLE IF NOT EXISTS account_watchlist (
              account_id TEXT NOT NULL,
              code       TEXT NOT NULL,
              added_at   TEXT NOT NULL,
              PRIMARY KEY (account_id, code)
            )""");
        db.execute("""
            CREATE TABLE IF NOT EXISTS portfolio_holdings (
              id         INTEGER PRIMARY KEY AUTOINCREMENT,
              account_id TEXT NOT NULL,
              code       TEXT NOT NULL,
              name       TEXT NOT NULL,
              shares     INTEGER NOT NULL,
              cost_basis TEXT NOT NULL,
              created_at TEXT NOT NULL
            )""");
        db.execute("""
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
        db.execute("CREATE INDEX IF NOT EXISTS idx_pt_account ON portfolio_trades(account_id)");
        db.execute("CREATE INDEX IF NOT EXISTS idx_ph_account ON portfolio_holdings(account_id)");
        LOG.info("AccountStore: tables initialized (sqlite)");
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
        Integer existing = count("SELECT COUNT(*) AS n FROM accounts");
        if (existing != null && existing > 0) return;

        String now = Instant.now().toString();
        db.transaction(() -> {
            insertAccount(DEFAULT_ID, "默认账户", "value", DEFAULT_INITIAL_CASH, now);

            Path cnJson = appDir.resolve("store/watchlist/cn.json");
            Set<String> codes = readWatchlistJson(cnJson);
            if (!codes.isEmpty()) {
                watchlistAddTx(DEFAULT_ID, codes);
                for (String c : codes) db.execute(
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
            if (obj.getString("cash") != null)
                db.execute("UPDATE accounts SET cash=? WHERE id=?", obj.getString("cash"), accountId);
            JsonArray trades = obj.getArray("trades");
            if (trades != null) for (int i = 0; i < trades.size(); i++) {
                JsonObject t = trades.getObject(i);
                db.execute("""
                    INSERT INTO portfolio_trades(account_id, trade_date, code, name, decision,
                        position, price, shares, fee, reason, created_at)
                    VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
                    accountId, t.getString("date"), t.getString("code"), t.getString("name"),
                    t.getString("decision"), t.getInt("position"), t.getString("price"),
                    t.getInt("shares"), t.getString("fee"), t.getString("reason"), now);
            }
            JsonArray holdings = obj.getArray("holdings");
            if (holdings != null) for (int i = 0; i < holdings.size(); i++) {
                JsonObject h = holdings.getObject(i);
                db.execute("""
                    INSERT INTO portfolio_holdings(account_id, code, name, shares, cost_basis, created_at)
                    VALUES(?,?,?,?,?,?)""",
                    accountId, h.getString("code"), h.getString("name"),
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
    private void ensureDefaultAccount() {
        Integer n = count("SELECT COUNT(*) AS n FROM accounts");
        if (n == null || n == 0)
            insertAccount(DEFAULT_ID, "默认账户", "value", DEFAULT_INITIAL_CASH,
                Instant.now().toString());
    }

    private void insertAccount(String id, String name, String style, BigDecimal initialCash, String now) {
        db.execute("""
            INSERT OR IGNORE INTO accounts(id, name, invest_style, cash, initial_cash, created_at)
            VALUES(?,?,?,?,?,?)""",
            id, name, style, initialCash.toPlainString(), initialCash.toPlainString(), now);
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
        for (AccountEntity e : db.query("SELECT * FROM accounts ORDER BY created_at")
                .list(AccountEntity.class))
            out.add(new Account(e.id(), e.name(), e.investStyle(),
                new BigDecimal(e.cash()), new BigDecimal(e.initialCash()), e.createdAt()));
        return out;
    }

    public Account account(String id) {
        String aid = id == null || id.isBlank() ? DEFAULT_ID : id;
        AccountEntity e = db.query("SELECT * FROM accounts WHERE id = ?", aid)
            .one(AccountEntity.class).orElse(null);
        return e == null ? null
            : new Account(e.id(), e.name(), e.investStyle(),
                new BigDecimal(e.cash()), new BigDecimal(e.initialCash()), e.createdAt());
    }

    /** 更新名称/风格。cash 不在此改（只随成交变动），初始资金不变（pnl 基准）。 */
    public void updateAccount(String id, String name, String investStyle) {
        db.execute("UPDATE accounts SET name = COALESCE(?, name), invest_style = COALESCE(?, invest_style) WHERE id = ?",
            name, investStyle, norm(id));
    }

    /** 删除账户。有持仓时拒绝（资金安全优先于便利）。 */
    public void deleteAccount(String id) {
        Integer lots = db.query("SELECT COUNT(*) AS n FROM portfolio_holdings WHERE account_id = ?", norm(id))
            .one(Row.class).map(r -> r.integer("n")).orElse(0);
        if (lots != null && lots > 0)
            throw new IllegalStateException("Account " + id + " still holds " + lots
                + " lot(s); clear positions first");
        db.transaction(() -> {
            db.execute("DELETE FROM account_watchlist WHERE account_id = ?", norm(id));
            db.execute("DELETE FROM portfolio_trades WHERE account_id = ?", norm(id));
            db.execute("DELETE FROM accounts WHERE id = ?", norm(id));
        });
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
        for (Row r : db.query("SELECT code FROM universe").list(Row.class))
            out.add(r.string("code"));
        return out;
    }

    public void universeAdd(Collection<String> codes) {
        String now = Instant.now().toString();
        db.transaction(() -> {
            for (String c : codes)
                db.execute("INSERT OR IGNORE INTO universe(code, added_at) VALUES(?,?)", c, now);
        });
    }

    // ═════════════════════════════════════════════════════════════
    // 账户自选
    // ═════════════════════════════════════════════════════════════

    public Set<String> watchlist(String accountId) {
        var out = new LinkedHashSet<String>();
        for (Row r : db.query(
                "SELECT code FROM account_watchlist WHERE account_id = ? ORDER BY added_at",
                norm(accountId)).list(Row.class))
            out.add(r.string("code"));
        return out;
    }

    public void watchlistAdd(String accountId, Collection<String> codes) {
        db.transaction(() -> watchlistAddTx(norm(accountId), codes));
    }

    private void watchlistAddTx(String accountId, Collection<String> codes) {
        String now = Instant.now().toString();
        for (String c : codes)
            db.execute("INSERT OR IGNORE INTO account_watchlist(account_id, code, added_at) VALUES(?,?,?)",
                accountId, c, now);
    }

    public void watchlistRemove(String accountId, Collection<String> codes) {
        db.transaction(() -> {
            for (String c : codes)
                db.execute("DELETE FROM account_watchlist WHERE account_id = ? AND code = ?",
                    norm(accountId), c);
        });
    }

    /** 全量替换账户自选（原 WatchlistSave 语义；空集合 = 显式清空）。 */
    public void watchlistReplace(String accountId, Collection<String> codes) {
        String aid = norm(accountId);
        String now = Instant.now().toString();
        db.transaction(() -> {
            db.execute("DELETE FROM account_watchlist WHERE account_id = ?", aid);
            watchlistAddTx(aid, codes);
        });
    }

    // ═════════════════════════════════════════════════════════════
    // 持仓 / 成交 / 现金
    // ═════════════════════════════════════════════════════════════

    /** 该账户全部持仓分批，FIFO 按 id 序。 */
    public List<Lot> holdings(String accountId) {
        List<Lot> out = new ArrayList<>();
        for (LotEntity e : db.query(
                "SELECT id, code, name, shares, cost_basis FROM portfolio_holdings WHERE account_id = ? ORDER BY id",
                norm(accountId)).list(LotEntity.class))
            out.add(new Lot(e.id(), e.code(), e.name(), e.shares(), new BigDecimal(e.costBasis())));
        return out;
    }

    public List<TradeRow> trades(String accountId, int limit) {
        List<TradeRow> out = new ArrayList<>();
        for (TradeEntity e : db.query("""
                SELECT trade_date, code, name, decision, position, price, shares, fee, reason
                FROM portfolio_trades WHERE account_id = ? ORDER BY id DESC LIMIT ?""",
                norm(accountId), limit).list(TradeEntity.class))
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
        String aid = norm(accountId);
        String now = Instant.now().toString();
        db.transaction(() -> {
            db.execute("""
                INSERT INTO portfolio_trades(account_id, trade_date, code, name, decision,
                    position, price, shares, fee, reason, created_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
                aid, trade.date(), trade.code(), trade.name(), trade.decision(),
                trade.position(), trade.price().toPlainString(), trade.shares(),
                trade.fee().toPlainString(), trade.reason(), now);
            db.execute("DELETE FROM portfolio_holdings WHERE account_id = ?", aid);
            for (Lot lot : allLotsAfter)
                db.execute("""
                    INSERT INTO portfolio_holdings(account_id, code, name, shares, cost_basis, created_at)
                    VALUES(?,?,?,?,?,?)""",
                    aid, lot.code(), lot.name(), lot.shares(), lot.costBasis().toPlainString(), now);
            db.execute("UPDATE accounts SET cash = ? WHERE id = ?", newCash.toPlainString(), aid);
        });
    }

    // ── helpers ────────────────────────────────────────────────

    private Integer count(String sql) {
        return db.query(sql).one(Row.class).map(r -> r.integer("n")).orElse(0);
    }

    private static String norm(String accountId) {
        return accountId == null || accountId.isBlank() ? DEFAULT_ID : accountId;
    }
}
