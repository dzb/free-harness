package com.jujin.harness.market.migration;
import com.jujin.harness.market.migration.RegistryAbsorbMigration;
import com.jujin.harness.market.store.AccountDbManager;
import com.jujin.harness.market.store.AccountStore;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** 账号分库专项 — 文件物理隔离、主库行迁移、删账户删文件、路径穿越拒绝。 */
class AccountSplitTest {

    private static Database db;
    private static Path dir;
    private static AccountStore store;

    @BeforeAll
    static void setUp(@TempDir Path d) {
        dir = d;
        db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + d.resolve("test.db") + "?busy_timeout=10000", "sa", ""));
        store = new AccountStore(db, d, new AccountDbManager(d.resolve("store/sqlite/accounts")));
    }

    @AfterAll
    static void tearDown() {
        store.closeAccountDbs();
        db.close();
    }

    @Test
    void perAccountFilesArePhysicallyIsolated() {
        var a = store.createAccount("隔离甲", "value", new BigDecimal("500000"));
        var b = store.createAccount("隔离乙", "momentum", new BigDecimal("600000"));

        store.watchlistAdd(a.id(), List.of("600519"));
        store.watchlistAdd(b.id(), List.of("000858"));

        // 物理隔离：两个文件，各自只含自己的行
        Path accountsDir = dir.resolve("store/sqlite/accounts");
        assertTrue(Files.exists(accountsDir.resolve(a.id() + ".db")), "账号甲库文件");
        assertTrue(Files.exists(accountsDir.resolve(b.id() + ".db")), "账号乙库文件");

        assertEquals(List.of("600519"), List.copyOf(store.watchlist(a.id())));
        assertEquals(List.of("000858"), List.copyOf(store.watchlist(b.id())));
    }

    @Test
    void cashIsPerAccountDbAndTradeUpdatesIt() {
        var a = store.createAccount("现金甲", "value", new BigDecimal("100000"));
        assertEquals(0, new BigDecimal("100000").compareTo(store.cashOf(a.id())));

        // 一次买入 1/2 仓位 → cash 减半，持仓落账号库
        store.recordTradeTx(a.id(),
            new AccountStore.TradeRow("2026-11-06", "600519", "贵州茅台", "BUY",
                50, new BigDecimal("10.00"), 5000, new BigDecimal("5.00"), "测试"),
            List.of(new AccountStore.Lot(1, "600519", "贵州茅台", 5000,
                new BigDecimal("10.00"))),
            new BigDecimal("50000"));
        assertEquals(0, new BigDecimal("50000").compareTo(store.cashOf(a.id())));
        assertEquals(1, store.holdings(a.id()).size());
    }

    @Test
    void legacyRegistryRowsAbsorbIntoAccountFiles(@TempDir Path migDir) throws Exception {
        // 预置"旧部署"：registry.db 里有 accounts 行 + 遗留账号域行 + 回测 runs
        Path regFile = migDir.resolve("registry.db");
        Database reg = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + regFile + "?busy_timeout=10000", "sa", ""));
        reg.execute("CREATE TABLE accounts(id TEXT PRIMARY KEY, name TEXT NOT NULL, "
            + "invest_style TEXT NOT NULL DEFAULT 'value', initial_cash TEXT NOT NULL, created_at TEXT NOT NULL)");
        reg.execute("INSERT INTO accounts(id, name, invest_style, initial_cash, created_at) "
            + "VALUES('legacy', '旧账号', 'value', '800000', '2026-01-01')");
        reg.execute("CREATE TABLE account_watchlist(account_id TEXT NOT NULL, code TEXT NOT NULL, "
            + "added_at TEXT NOT NULL, PRIMARY KEY(account_id, code))");
        reg.execute("INSERT INTO account_watchlist(account_id, code, added_at) VALUES('legacy', '601318', '2026-01-02')");
        reg.execute("CREATE TABLE portfolio_holdings(id INTEGER PRIMARY KEY AUTOINCREMENT, account_id TEXT NOT NULL, "
            + "code TEXT NOT NULL, name TEXT NOT NULL, shares INTEGER NOT NULL, cost_basis TEXT NOT NULL, created_at TEXT NOT NULL)");
        reg.execute("INSERT INTO portfolio_holdings(account_id, code, name, shares, cost_basis, created_at) "
            + "VALUES('legacy', '600036', '招商银行', 1000, '35.00', '2026-01-03')");
        reg.execute("CREATE TABLE portfolio_trades(id INTEGER PRIMARY KEY AUTOINCREMENT, account_id TEXT NOT NULL, "
            + "trade_date TEXT NOT NULL, code TEXT NOT NULL, name TEXT NOT NULL, decision TEXT NOT NULL, "
            + "position INTEGER NOT NULL, price TEXT NOT NULL, shares INTEGER NOT NULL, fee TEXT NOT NULL, "
            + "reason TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL)");
        reg.execute("INSERT INTO portfolio_trades(account_id, trade_date, code, name, decision, position, price, shares, fee, reason, created_at) "
            + "VALUES('legacy', '2026-01-04', '600036', '招商银行', 'BUY', 50, '35.00', 1000, '5.00', '', '2026-01-04')");
        reg.execute("CREATE TABLE backtest_runs(id TEXT PRIMARY KEY, strategy_id TEXT NOT NULL, "
            + "start_date TEXT NOT NULL, end_date TEXT NOT NULL, capital TEXT NOT NULL, status TEXT NOT NULL, "
            + "submitted_at TEXT NOT NULL)");
        reg.execute("INSERT INTO backtest_runs(id, strategy_id, start_date, end_date, capital, status, submitted_at) "
            + "VALUES('bt-absorb', 'value', '2025-01-01', '2025-06-30', '1000000', 'completed', '2026-11-01')");
        reg.close();

        Path expFile = migDir.resolve("experiments.db");
        RegistryAbsorbMigration.run(regFile, new AccountDbManager(dir.resolve("store/sqlite/accounts")), expFile);

        // registry.db 已归档删除（快照即留档）
        assertFalse(Files.exists(regFile), "registry.db 应被归档删除");
        assertTrue(Files.exists(migDir.resolve("registry.db.absorbed.bak")), "快照留档必须存在");

        // AccountStore（同账号库目录）看到 legacy 账户及其全部账号态
        var a = store.account("legacy");
        assertNotNull(a, "accounts 行应吸收为账号库 account_info");
        assertEquals(List.of("601318"), List.copyOf(store.watchlist("legacy")));
        assertEquals(1, store.holdings("legacy").size());
        assertEquals(1, store.trades("legacy", 10).size());

        // 实验数据落 experiments.db
        try (Database exp = Database.create(PoolConfig.defaults(
                "jdbc:sqlite:" + expFile + "?busy_timeout=10000", "sa", ""))) {
            Integer n = exp.query("SELECT COUNT(*) AS n FROM backtest_runs WHERE id='bt-absorb'")
                .one(com.jujin.freeway.db.Row.class).map(r -> r.integer("n")).orElse(0);
            assertEquals(1, n, "backtest_runs 应并入 experiments.db");
        }
    }

    @Test
    void absorbMigrationIsNoOpWithoutRegistry(@TempDir Path migDir) {
        Path regFile = migDir.resolve("registry.db");
        RegistryAbsorbMigration.run(regFile, new AccountDbManager(migDir.resolve("store/accounts")),
            migDir.resolve("experiments.db"));
        assertFalse(Files.exists(regFile));
    }

    @Test
    void deleteAccountRemovesFile() {
        var a = store.createAccount("短命户", "value", new BigDecimal("100000"));
        Path file = dir.resolve("store/sqlite/accounts/" + a.id() + ".db");
        assertTrue(Files.exists(file));
        store.deleteAccount(a.id());
        assertFalse(Files.exists(file), "删账户应删账号库文件");
        assertNull(store.account(a.id()));
    }

    @Test
    void pathTraversalIdsRejected() {
        assertThrows(IllegalArgumentException.class,
            () -> store.watchlist("../../etc/passwd"));
        assertThrows(IllegalArgumentException.class,
            () -> store.watchlist("a/b"));
        assertThrows(IllegalArgumentException.class,
            () -> store.watchlist(".."));
    }
}
