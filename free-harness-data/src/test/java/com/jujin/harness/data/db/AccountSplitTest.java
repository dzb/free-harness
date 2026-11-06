package com.jujin.harness.data.db;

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
        store = new AccountStore(db, d, new AccountDbManager(d.resolve("store/sqlite")),
            new UserDatabases() { @Override public Database registry() { return db; } });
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
    void legacyMainDbRowsMigrateIntoAccountFiles() {
        // 预置"旧部署"：主库里有账号域行（模拟分库前的库）
        db.execute("INSERT OR IGNORE INTO accounts(id, name, invest_style, initial_cash, created_at) "
            + "VALUES('legacy', '旧账号', 'value', '800000', '2026-01-01')");
        db.execute("INSERT OR IGNORE INTO account_watchlist(account_id, code, added_at) "
            + "VALUES('legacy', '601318', '2026-01-02')");
        db.execute("INSERT OR IGNORE INTO portfolio_holdings(account_id, code, name, shares, cost_basis, created_at) "
            + "VALUES('legacy', '600036', '招商银行', 1000, '35.00', '2026-01-03')");
        db.execute("INSERT INTO portfolio_trades(account_id, trade_date, code, name, decision, "
            + "position, price, shares, fee, reason, created_at) "
            + "VALUES('legacy', '2026-01-04', '600036', '招商银行', 'BUY', 50, '35.00', 1000, '5.00', '', '2026-01-04')");

        // 新 store 实例（同主库）触发迁移
        var migrated = new AccountStore(db, dir,
            new AccountDbManager(dir.resolve("store/sqlite/migrated")),
            new UserDatabases() { @Override public Database registry() { return db; } });
        var a = migrated.account("legacy");
        assertNotNull(a);
        assertEquals(List.of("601318"), List.copyOf(migrated.watchlist("legacy")));
        assertEquals(1, migrated.holdings("legacy").size());
        assertEquals(1, migrated.trades("legacy", 10).size());

        // 主库旧行已清
        Integer left = db.query("SELECT COUNT(*) AS n FROM account_watchlist WHERE account_id='legacy'")
            .one(com.jujin.freeway.db.Row.class).map(r -> r.integer("n")).orElse(0);
        assertEquals(0, left, "主库旧行应被清空");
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
