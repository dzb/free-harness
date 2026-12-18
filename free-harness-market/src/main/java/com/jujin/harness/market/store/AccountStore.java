package com.jujin.harness.market.store;
import com.jujin.harness.market.store.db.AccountDbManager;

import com.jujin.harness.market.collector.DataCollector;
import com.jujin.harness.market.migration.RegistryAbsorbMigration;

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
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 多账户存储 — 无注册表设计：账号库文件即账号（cindy 模式的彻底版）。
 *
 * <p>语义拆分（原 WatchlistStore 单文件把两个概念混在一起）：
 * <ul>
 *   <li><b>universe</b> — 数据采集域，全市场同步（{@code MarketStockListService} 灌入，
 *       DataCollector/Bootstrap 消费）。系统级，与账户无关，落 market.db。</li>
 *   <li><b>accounts/{id}.db</b> — 每账号一个 SQLite 文件，含全部账号态：
 *       account_info（元数据，原 registry.db accounts 行）+ account_state（现金）+
 *       watchlist/holdings/trades。目录扫描（{@link AccountDbManager#storedIds}）
 *       即注册表——没有独立的 registry.db 可忘改。</li>
 * </ul>
 *
 * <p>金额列用 TEXT 存 BigDecimal（避免 REAL 漂移）；成交 = 插 trade + 全量重写该账户
 * holdings + 更新 cash，包在 {@link Database#transaction} 里（单文件事务，原子性由
 * 同文件保证）。旧 JSON（watchlist/cn.json、portfolio.json）一次性幂等迁移进 default
 * 账户后改名 .bak；旧 registry.db 由 {@link RegistryAbsorbMigration} 分发归档。
 */
public final class AccountStore {

    private static final Logger LOG = LoggerFactory.getLogger(AccountStore.class);

    public static final String DEFAULT_ID = "default";
    public static final BigDecimal DEFAULT_INITIAL_CASH = new BigDecimal("1000000");
    public static final BigDecimal MAX_INITIAL_CASH = new BigDecimal("1000000000000"); // 1e12 上限防溢出

    private final Database marketDb;      // 公共域（universe）
    private final Path dataRoot;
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
                           BigDecimal fee, String reason, String researchDecision) {
        /** 兼容旧 9 参构造（无研究评级）。 */
        public TradeRow(String date, String code, String name, String decision,
                        int position, BigDecimal price, int shares,
                        BigDecimal fee, String reason) {
            this(date, code, name, decision, position, price, shares, fee, reason, "");
        }
    }

    record AccountEntity(String id, String name, String investStyle,
                         String initialCash, String createdAt) {}

    record LotEntity(Integer id, String code, String name, Integer shares, String costBasis) {}

    record TradeEntity(String tradeDate, String code, String name, String decision,
                       Integer position, String price, Integer shares, String fee, String reason,
                       String researchDecision) {}

    @Inject
    public AccountStore(Database marketDb, @Inject("dataRoot") Path dataRoot,
                        AccountDbManager accountDbs) {
        this.marketDb = marketDb;
        this.dataRoot = dataRoot;
        this.accountDbs = accountDbs;
        ensureTables();
        migrateFromJson();
        ensureDefaultAccount();
    }

    /** 账号域连接（account_info/account_state/watchlist/holdings/trades — 文件即隔离）。 */
    private Database adb(String accountId) {
        return accountDbs.forAccount(norm(accountId));
    }

    /** A10：execute/state/delete/update 共用的账户级临界区（跨实例/跨进程）。 */
    public <T> T withAccountLock(String accountId, java.util.function.Supplier<T> action) {
        return accountDbs.withAccountLock(norm(accountId), action);
    }

    /** 供关闭钩子：统一关闭账号库连接。 */
    public void closeAccountDbs() {
        accountDbs.closeAll();
    }

    // ═════════════════════════════════════════════════════════════
    // Schema
    // ═════════════════════════════════════════════════════════════

    private void ensureTables() {
        // 公共域（universe 采集域）在 marketDb；账号域六表在 accounts/{id}.db（打开时建）
        marketDb.execute("""
            CREATE TABLE IF NOT EXISTS universe (
              code     TEXT PRIMARY KEY,
              added_at TEXT NOT NULL
            )""");
        LOG.info("AccountStore: universe 表初始化完成（账号域在 accounts/{id}.db，无注册表）");
    }

    // ═════════════════════════════════════════════════════════════
    // 一次性迁移：旧 JSON → default 账户（幂等）
    // ═════════════════════════════════════════════════════════════

    /**
     * 旧 watchlist/{cn,hk}.json 与 portfolio.json → default 账号库。仅当还没有任何
     * 账号库文件时执行；成功后旧文件改名 {@code *.bak-migrated}（不删除，可人工核对）。
     * HK/US 遗留文件不迁移（A 股单市场后即死数据），仅改名归档。
     */
    void migrateFromJson() {
        if (!accountDbs.storedIds().isEmpty()) return;

        String now = Instant.now().toString();
        insertAccount(DEFAULT_ID, "默认账户", "value", DEFAULT_INITIAL_CASH, now);
        Database adb = accountDbs.forAccount(DEFAULT_ID);

        Path cnJson = dataRoot.resolve("store/watchlist/cn.json");
        Set<String> codes = readWatchlistJson(cnJson);
        if (!codes.isEmpty()) {
            watchlistAddTx(adb, codes);
            for (String c : codes) marketDb.execute(
                "INSERT OR IGNORE INTO universe(code, added_at) VALUES(?,?)", c, now);
            renameMigrated(cnJson);
            LOG.info("Migrated {} watchlist codes from {} to default account",
                codes.size(), cnJson.getFileName());
        }
        // HK/US 遗留：归档不迁移
        for (String legacy : new String[]{"hk.json", "us.json"}) {
            Path p = dataRoot.resolve("store/watchlist/" + legacy);
            if (Files.exists(p)) renameMigrated(p);
        }

        Path portfolioJson = dataRoot.resolve("portfolio.json");
        if (Files.exists(portfolioJson)) {
            migratePortfolioJson(DEFAULT_ID, portfolioJson, now);
            renameMigrated(portfolioJson);
        }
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
            adb.transaction(() -> {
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
            });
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
    // 账户 CRUD（注册表 = accounts/ 目录本身）
    // ═════════════════════════════════════════════════════════════

    /** 确保 default 账户存在（首次启动种子；或 default.db 存在但 account_info 空的修复）。 */
    private void ensureDefaultAccount() {
        if (account(DEFAULT_ID) != null) return;
        // 2026-11-07 回退兜底：上一版曾把 default 改名 local（文件侧由 AccountDbManager 反改名）
        if (accountDbs.exists("local") && !accountDbs.exists(DEFAULT_ID)) {
            Database localDb = accountDbs.forAccount("local");
            var row = localDb.query("SELECT * FROM account_info WHERE id = 'local'")
                .one(AccountEntity.class).orElse(null);
            if (row != null) {
                Database adb = accountDbs.forAccount(DEFAULT_ID);
                adb.execute("INSERT OR REPLACE INTO account_info(id, name, invest_style, "
                        + "initial_cash, created_at) VALUES(?,?,?,?,?)",
                    DEFAULT_ID, row.name(), row.investStyle(), row.initialCash(), row.createdAt());
                LOG.info("账号修复: local 的 account_info 已并入 default");
            }
        }
        if (account(DEFAULT_ID) == null)
            insertAccount(DEFAULT_ID, "默认账户", "value", DEFAULT_INITIAL_CASH,
                Instant.now().toString());
    }

    /** 写 account_info + 初始现金（账号库内同事务）。已存在的 info/cash 不覆盖。 */
    private void insertAccount(String id, String name, String style, BigDecimal initialCash, String now) {
        Database adb = accountDbs.forAccount(id);
        adb.transaction(() -> {
            adb.execute("INSERT OR IGNORE INTO account_info(id, name, invest_style, initial_cash, created_at) "
                + "VALUES(?,?,?,?,?)", id, name, style, initialCash.toPlainString(), now);
            adb.execute("INSERT OR IGNORE INTO account_state(key, value) VALUES('cash', ?)",
                initialCash.toPlainString());
        });
    }

    /** 创建账户。id 由 slug(name) 派生，冲突时加字母后缀。 */
    public Account createAccount(String name, String investStyle, BigDecimal initialCash) {
        String base = slug(name);
        // 轮次 3 修复 M5：exists 检查挪进 AccountDbManager 的同步边界（此前与
        // insertAccount 之间的 TOCTOU 窗口可产生静默半建账户）
        if (name == null || name.isBlank()) throw new IllegalArgumentException("账户名称不能为空");
        if (name.length() > 80) throw new IllegalArgumentException("账户名称不能超过 80 字符");
        BigDecimal cash = initialCash == null ? DEFAULT_INITIAL_CASH : initialCash;
        if (cash.signum() <= 0) throw new IllegalArgumentException("初始资金必须大于 0");
        if (cash.compareTo(MAX_INITIAL_CASH) > 0) throw new IllegalArgumentException("初始资金超过上限");
        if (cash.stripTrailingZeros().scale() > 2) throw new IllegalArgumentException("初始资金最多 2 位小数");
        String id = accountDbs.claimUniqueSlug(base);
        if (id == null) throw new IllegalStateException("Cannot derive unique account id for " + name);
        insertAccount(id, name.strip(), investStyle != null && !investStyle.isBlank() ? investStyle : "value",
            cash, Instant.now().toString());
        return account(id);
    }

    public List<Account> accounts() {
        List<Account> out = new ArrayList<>();
        for (String id : accountDbs.storedIds()) {
            Account a = account(id);
            if (a != null) out.add(a);
        }
        out.sort(Comparator.comparing(Account::createdAt));
        return out;
    }

    public Account account(String id) {
        String aid = norm(id);
        if (!accountDbs.exists(aid)) return null;
        Database adb = accountDbs.forAccount(aid);
        AccountEntity e = adb.query("SELECT * FROM account_info WHERE id = ?", aid)
            .one(AccountEntity.class).orElse(null);
        return e == null ? null : assemble(e);
    }

    /** account_info 行 + 账号库现金 → Account（cash 在账号库 account_state）。 */
    private Account assemble(AccountEntity e) {
        BigDecimal cash = new BigDecimal(e.initialCash());
        try {
            Database adb = accountDbs.forAccount(e.id());
            var row = adb.query("SELECT value FROM account_state WHERE key = 'cash'")
                .one(Row.class).orElse(null);
            if (row != null && row.asString("value") != null)
                cash = new BigDecimal(row.asString("value"));
        } catch (Exception ex) {
            LOG.warn("读取账号 {} 现金失败（回退初始资金）: {}", e.id(), ex.getMessage());
        }
        return new Account(e.id(), e.name(), e.investStyle(), cash,
            new BigDecimal(e.initialCash()), e.createdAt());
    }

    /** 更新名称/风格。cash 不在此改（只随成交变动），初始资金不变（pnl 基准）。 */
    public void updateAccount(String id, String name, String investStyle) {
        String aid = norm(id);
        if (account(aid) == null) throw new IllegalArgumentException("账户不存在: " + id);
        withAccountLock(aid, () -> {
            String n = name == null ? null : name.strip();
            if (n != null && (n.isBlank() || n.length() > 80)) {
                throw new IllegalArgumentException("账户名称长度需在 1-80");
            }
            adb(aid).execute(
                "UPDATE account_info SET name = COALESCE(?, name), "
                + "invest_style = COALESCE(?, invest_style) WHERE id = ?",
                n, investStyle == null ? null : investStyle.strip(), aid);
            return null;
        });
    }

    /** 删除账户。有持仓时拒绝（资金安全优先于便利）。删文件即删账户（文件即账号）。 */
    public void deleteAccount(String id) {
        String aid = norm(id);
        if (account(aid) == null) throw new IllegalArgumentException("账户不存在: " + id);
        withAccountLock(aid, () -> {
            if (account(aid) == null) throw new IllegalArgumentException("账户不存在: " + id);
            Integer lots = adb(aid).query("SELECT COUNT(*) AS n FROM portfolio_holdings")
                .one(Row.class).map(r -> r.asInt("n")).orElse(0);
            if (lots != null && lots > 0)
                throw new IllegalStateException("Account " + aid + " still holds " + lots
                    + " lot(s); clear positions first");
            accountDbs.deleteAccountDb(aid);   // 先 close 再 delete 文件（EBUSY 教训）
            return null;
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
        for (Row r : marketDb.query("SELECT code FROM universe").list(Row.class))
            out.add(r.asString("code"));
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

    /** 自选语境 — 为什么关注（note）与什么条件触发复核（trigger）。 */
    public record WatchItem(String code, String note, String trigger, String addedAt) {}

    public Set<String> watchlist(String accountId) {
        var out = new LinkedHashSet<String>();
        if (!accountDbs.exists(norm(accountId))) return out;
        for (Row r : adb(accountId)
                .query("SELECT code FROM account_watchlist ORDER BY added_at").list(Row.class))
            out.add(r.asString("code"));
        return out;
    }

    /** 自选全量（含语境）；采集/诊断等只要代码的场景继续用 {@link #watchlist(String)}。 */
    public List<WatchItem> watchlistItems(String accountId) {
        var out = new ArrayList<WatchItem>();
        if (!accountDbs.exists(norm(accountId))) return out;
        for (Row r : adb(accountId)
                .query("SELECT code, note, trigger_condition, added_at FROM account_watchlist"
                    + " ORDER BY added_at, code").list(Row.class)) {
            out.add(new WatchItem(r.asString("code"), nz(r.asString("note")),
                nz(r.asString("trigger_condition")), nz(r.asString("added_at"))));
        }
        return out;
    }

    private static String nz(String v) { return v != null ? v : ""; }

    public void watchlistAdd(String accountId, Collection<String> codes) {
        Database adb = adb(accountId);
        adb.transaction(() -> watchlistAddTx(adb, codes));
    }

    /** 加入自选并写入语境（已存在则更新语境，不清空已有值）。 */
    public void watchlistAddWithContext(String accountId, Collection<String> codes,
                                        String note, String trigger) {
        Database adb = adb(accountId);
        adb.transaction(() -> {
            watchlistAddTx(adb, codes);
            for (String c : codes) {
                if (note != null && !note.isBlank())
                    adb.execute("UPDATE account_watchlist SET note = ? WHERE code = ?", note.strip(), c);
                if (trigger != null && !trigger.isBlank())
                    adb.execute("UPDATE account_watchlist SET trigger_condition = ? WHERE code = ?",
                        trigger.strip(), c);
            }
        });
    }

    /**
     * 更新一只自选股的语境；返回 false 表示不在自选里。
     *
     * <p>{@code null} = 保留原值，空字符串 = 显式清空（只更新触发条件时不会误清关注理由）。
     */
    public boolean watchlistSetContext(String accountId, String code, String note, String trigger) {
        var current = watchlistItems(accountId).stream()
            .filter(i -> i.code().equals(code)).findFirst().orElse(null);
        if (current == null) return false;
        Database adb = adb(accountId);
        var res = adb.execute("UPDATE account_watchlist SET note = ?, trigger_condition = ?"
            + " WHERE code = ?",
            note != null ? note : current.note(),
            trigger != null ? trigger : current.trigger(),
            code);
        return res.rows() > 0;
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

    /** 全量替换账户自选（原 WatchlistSave 语义；空集合 = 显式清空）。
     *  保留仍在新集合里的代码的语境（note/trigger）——UI 整表保存不应抹掉研究记录。 */
    public void watchlistReplace(String accountId, Collection<String> codes) {
        Database adb = adb(accountId);
        var keep = new LinkedHashSet<>(codes);
        adb.transaction(() -> {
            var existing = new ArrayList<String>();
            for (Row r : adb.query("SELECT code FROM account_watchlist").list(Row.class))
                existing.add(r.asString("code"));
            for (String c : existing)
                if (!keep.contains(c)) adb.execute("DELETE FROM account_watchlist WHERE code = ?", c);
            watchlistAddTx(adb, keep);
        });
    }

    // ═════════════════════════════════════════════════════════════
    // 价格预警（账户域）
    // ═════════════════════════════════════════════════════════════

    /** 价格预警 — 与自选同库；独立表以容纳"不在自选里的代码"（诊断闭环自动建单）。 */
    public record AlertItem(String code, String name, BigDecimal target,
                            String direction, boolean triggered, String createdAt) {}

    public List<AlertItem> alerts(String accountId) {
        var out = new ArrayList<AlertItem>();
        if (!accountDbs.exists(norm(accountId))) return out;
        for (Row r : adb(accountId).query(
                "SELECT code, name, target, direction, triggered, created_at"
                    + " FROM account_alerts ORDER BY created_at, code").list(Row.class)) {
            BigDecimal target = null;
            try { target = new BigDecimal(r.asString("target")); } catch (Exception ignored) { }
            if (target == null) continue;
            out.add(new AlertItem(r.asString("code"), nz(r.asString("name")), target,
                nz(r.asString("direction")), r.asLong("triggered") != 0,
                nz(r.asString("created_at"))));
        }
        return out;
    }

    /** 新增/更新预警（同码覆盖，重置 triggered 状态）。 */
    public void alertSet(String accountId, String code, String name,
                         BigDecimal target, String direction) {
        if (code == null || code.isBlank() || target == null) return;
        String dir = direction == null || direction.isBlank() ? "below" : direction.strip();
        adb(accountId).execute("""
            INSERT INTO account_alerts(code, name, target, direction, triggered, created_at)
            VALUES(?,?,?,?,0,?)
            ON CONFLICT(code) DO UPDATE SET name=excluded.name, target=excluded.target,
              direction=excluded.direction, triggered=0, created_at=excluded.created_at""",
            code.strip(), name == null || name.isBlank() ? code.strip() : name.strip(),
            target.toPlainString(), dir, Instant.now().toString());
    }

    public void alertRemove(String accountId, String code) {
        if (code == null || code.isBlank()) return;
        adb(accountId).execute("DELETE FROM account_alerts WHERE code = ?", code.strip());
    }

    public void alertMarkTriggered(String accountId, String code) {
        if (code == null || code.isBlank()) return;
        adb(accountId).execute("UPDATE account_alerts SET triggered = 1 WHERE code = ?",
            code.strip());
    }

    // ═════════════════════════════════════════════════════════════
    // 持仓 / 成交 / 现金
    // ═════════════════════════════════════════════════════════════

    /** 该账户全部持仓分批，FIFO 按 id 序。 */
    public List<Lot> holdings(String accountId) {
        List<Lot> out = new ArrayList<>();
        if (!accountDbs.exists(norm(accountId))) return out;
        for (LotEntity e : adb(accountId).query(
                "SELECT id, code, name, shares, cost_basis FROM portfolio_holdings ORDER BY id")
                .list(LotEntity.class))
            out.add(new Lot(e.id(), e.code(), e.name(), e.shares(), new BigDecimal(e.costBasis())));
        return out;
    }

    public List<TradeRow> trades(String accountId, int limit) {
        List<TradeRow> out = new ArrayList<>();
        if (!accountDbs.exists(norm(accountId))) return out;
        for (TradeEntity e : adb(accountId).query(
                "SELECT trade_date, code, name, decision, position, price, shares, fee, reason, research_decision "
                + "FROM portfolio_trades ORDER BY id DESC LIMIT ?",
                limit).list(TradeEntity.class))
            out.add(new TradeRow(e.tradeDate(), e.code(), e.name(), e.decision(),
                e.position(), new BigDecimal(e.price()), e.shares(),
                new BigDecimal(e.fee()), e.reason(), nz(e.researchDecision())));
        return out;
    }

    /** 当日全部成交（不截断最近 N 笔）— T+1 可卖数量必须看全量买入。 */
    public List<TradeRow> tradesOn(String accountId, String date) {
        List<TradeRow> out = new ArrayList<>();
        if (!accountDbs.exists(norm(accountId))) return out;
        for (TradeEntity e : adb(accountId).query(
                "SELECT trade_date, code, name, decision, position, price, shares, fee, reason, research_decision "
                + "FROM portfolio_trades WHERE trade_date = ? ORDER BY id",
                date).list(TradeEntity.class))
            out.add(new TradeRow(e.tradeDate(), e.code(), e.name(), e.decision(),
                e.position(), new BigDecimal(e.price()), e.shares(),
                new BigDecimal(e.fee()), e.reason(), nz(e.researchDecision())));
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
        if (account(accountId) == null) throw new IllegalArgumentException("账户不存在: " + accountId);
        if (trade == null || newCash == null || newCash.signum() < 0) {
            throw new IllegalArgumentException("成交/现金非法（现金不得为负）");
        }
        if (allLotsAfter == null) throw new IllegalArgumentException("持仓不能为空");
        long totalShares = 0;
        for (Lot lot : allLotsAfter) {
            if (lot == null || lot.shares() <= 0) throw new IllegalArgumentException("持仓股数必须为正");
            totalShares += lot.shares();
        }
        if (totalShares > Integer.MAX_VALUE) throw new IllegalArgumentException("持仓总股数溢出");
        Database adb = adb(accountId);
        String now = Instant.now().toString();
        // 单账号库内事务 —— trade+holdings+cash 原子性由同文件保证
        adb.transaction(() -> {
            adb.execute(
                "INSERT INTO portfolio_trades(trade_date, code, name, decision, "
                + "position, price, shares, fee, reason, research_decision, created_at) "
                + "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                trade.date(), trade.code(), trade.name(), trade.decision(),
                trade.position(), trade.price().toPlainString(), trade.shares(),
                trade.fee().toPlainString(), trade.reason(),
                trade.researchDecision() == null ? "" : trade.researchDecision(), now);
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

    private static String norm(String accountId) {
        if (accountId == null) return DEFAULT_ID;
        String s = accountId.strip();
        return s.isEmpty() ? DEFAULT_ID : s;
    }
}
