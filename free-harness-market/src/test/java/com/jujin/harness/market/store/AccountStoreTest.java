package com.jujin.harness.market.store;

import com.jujin.harness.testkit.TestDbs;
import com.jujin.harness.market.store.db.AccountDbManager;
import com.jujin.harness.market.store.AccountStore;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * AccountStore 真实 SQLite 集成测试 — 账户 CRUD、自选、universe、
 * 事务化成交落库、旧 JSON 幂等迁移。
 */
class AccountStoreTest {

    private static Database db;
    private static AccountStore store;

    @BeforeAll
    static void setUp(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir);
        db = TestDbs.tempSqlite(dir);
        // 空 appDir：无旧 JSON，迁移应为 no-op
        store = new AccountStore(db, dir, new AccountDbManager(dir.resolve("store/sqlite/accounts")));
    }

    @AfterAll
    static void tearDown() {
        // Windows：@TempDir 删除前必须释放账号库与主库句柄
        if (store != null) store.closeAccountDbs();
        if (db != null) db.close();
    }

    @Test
    void defaultAccountSeededOnFirstAccess() {
        var a = store.account(AccountStore.DEFAULT_ID);
        assertNotNull(a, "default account must exist");
        assertEquals("value", a.investStyle());
        assertEquals(0, new BigDecimal("1000000").compareTo(a.initialCash()));
        // 共享静态 db：其他用例（持仓户/自选户/交易户）会累积账户——顺序敏感的
        // size()==1 断言改为只断言 default 存在（审计 2026-11-18 P2-3）
        assertTrue(store.accounts().stream().anyMatch(x -> x.id().equals(AccountStore.DEFAULT_ID)),
            "default account must be listed");
    }

    @Test
    void createListUpdateDeleteRoundTrip() {
        var a = store.createAccount("价值主力", "garp", new BigDecimal("500000"));
        assertNotNull(a);
        // 共享静态 db 下各测试会累积账户 — 只断言本账户出现且删除后消失
        assertTrue(store.accounts().stream().anyMatch(x -> x.id().equals(a.id())));

        store.updateAccount(a.id(), "价值主力二号", "value");
        var updated = store.account(a.id());
        assertEquals("价值主力二号", updated.name());
        assertEquals("value", updated.investStyle());
        // 初始资金不随 update 变
        assertEquals(0, new BigDecimal("500000").compareTo(updated.initialCash()));

        store.deleteAccount(a.id());
        assertNull(store.account(a.id()));
    }

    @Test
    void deleteRejectedWhileHoldingLots() {
        var a = store.createAccount("持仓户", "value", null);
        store.recordTradeTx(a.id(),
            new AccountStore.TradeRow("2026-11-05", "600519", "贵州茅台", "BUY",
                10, new BigDecimal("1200"), 100, new BigDecimal("35"), "测试建仓"),
            List.of(new AccountStore.Lot(0, "600519", "贵州茅台", 100, new BigDecimal("1200"))),
            new BigDecimal("879965"));
        assertThrows(IllegalStateException.class, () -> store.deleteAccount(a.id()));
    }

    @Test
    void watchlistAddRemoveReplace() {
        var a = store.createAccount("自选户", "momentum", null);
        store.watchlistAdd(a.id(), Set.of("600519", "000858"));
        assertEquals(Set.of("600519", "000858"), store.watchlist(a.id()));

        store.watchlistRemove(a.id(), Set.of("600519"));
        assertEquals(Set.of("000858"), store.watchlist(a.id()));

        store.watchlistReplace(a.id(), Set.of("300750"));
        assertEquals(Set.of("300750"), store.watchlist(a.id()));
        // default 账户的自选不受影响（账户隔离）
        assertNotEquals(store.watchlist(a.id()), store.watchlist(AccountStore.DEFAULT_ID));
    }

    @Test
    void watchlistContextSurvivesReplace() {
        var a = store.createAccount("语境户", "value", null);
        store.watchlistAddWithContext(a.id(), Set.of("600519"),
            "高端白酒提价预期", "跌破 1500 复核");
        var item = store.watchlistItems(a.id()).get(0);
        assertEquals("高端白酒提价预期", item.note());
        assertEquals("跌破 1500 复核", item.trigger());

        // 整表保存（UI 路径）保留仍在新集合里的代码的语境
        store.watchlistReplace(a.id(), Set.of("600519", "300750"));
        var kept = store.watchlistItems(a.id()).stream()
            .filter(i -> i.code().equals("600519")).findFirst().orElseThrow();
        assertEquals("高端白酒提价预期", kept.note());
        assertEquals("跌破 1500 复核", kept.trigger());

        // 只更新触发条件（note=null）不得清掉关注理由
        assertTrue(store.watchlistSetContext(a.id(), "600519", null, "站上 1800 复核"));
        var partial = store.watchlistItems(a.id()).stream()
            .filter(i -> i.code().equals("600519")).findFirst().orElseThrow();
        assertEquals("高端白酒提价预期", partial.note());
        assertEquals("站上 1800 复核", partial.trigger());

        // 单股更新 + 显式清空
        assertTrue(store.watchlistSetContext(a.id(), "600519", "", "站上 1800 复核"));
        var updated = store.watchlistItems(a.id()).stream()
            .filter(i -> i.code().equals("600519")).findFirst().orElseThrow();
        assertEquals("", updated.note());
        assertEquals("站上 1800 复核", updated.trigger());
        assertFalse(store.watchlistSetContext(a.id(), "000001", "x", "y"),
            "不在自选的代码返回 false，不暗中插入");
    }

    @Test
    void alertsArePerAccountAndResetOnUpdate() {
        var a = store.createAccount("预警户", "value", null);
        store.alertSet(a.id(), "600519", "贵州茅台", new BigDecimal("1500"), "below");
        var first = store.alerts(a.id()).stream()
            .filter(x -> x.code().equals("600519")).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("1500").compareTo(first.target()));
        assertEquals("below", first.direction());
        assertFalse(first.triggered());

        store.alertMarkTriggered(a.id(), "600519");
        assertTrue(store.alerts(a.id()).stream()
            .filter(x -> x.code().equals("600519")).findFirst().orElseThrow().triggered());

        // 更新目标价重置 triggered；账户隔离
        store.alertSet(a.id(), "600519", "贵州茅台", new BigDecimal("1600"), "above");
        var updated = store.alerts(a.id()).stream()
            .filter(x -> x.code().equals("600519")).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("1600").compareTo(updated.target()));
        assertEquals("above", updated.direction());
        assertFalse(updated.triggered());
        assertTrue(store.alerts(AccountStore.DEFAULT_ID).isEmpty(), "预警不得串账户");

        store.alertRemove(a.id(), "600519");
        assertTrue(store.alerts(a.id()).isEmpty());
    }

    @Test
    void universeIsolatedFromAccountWatchlist() {
        store.universeAdd(Set.of("688017"));
        assertTrue(store.universe().contains("688017"));
        // universe 不是任何账户的自选
        for (var a : store.accounts())
            assertFalse(store.watchlist(a.id()).contains("688017"),
                "universe codes must not leak into account watchlists");
    }

    @Test
    void tradeTxIsAtomicAndFifo() {
        var a = store.createAccount("交易户", "value", new BigDecimal("1000000"));

        // 买入两批
        var lots1 = List.of(new AccountStore.Lot(0, "600519", "贵州茅台", 100, new BigDecimal("1200")));
        store.recordTradeTx(a.id(),
            new AccountStore.TradeRow("2026-11-05", "600519", "贵州茅台", "BUY",
                10, new BigDecimal("1200"), 100, new BigDecimal("35"), "首仓"),
            lots1, new BigDecimal("879965"));
        var lots2 = List.of(new AccountStore.Lot(0, "600519", "贵州茅台", 100, new BigDecimal("1200")),
                            new AccountStore.Lot(0, "600519", "贵州茅台", 50, new BigDecimal("1180")));
        store.recordTradeTx(a.id(),
            new AccountStore.TradeRow("2026-11-05", "600519", "贵州茅台", "BUY",
                5, new BigDecimal("1180"), 50, new BigDecimal("30"), "加仓"),
            lots2, new BigDecimal("819935"));

        var holdings = store.holdings(a.id());
        assertEquals(2, holdings.size(), "two FIFO lots");
        assertEquals("1200", holdings.get(0).costBasis().toPlainString());
        assertEquals("1180", holdings.get(1).costBasis().toPlainString());

        var trades = store.trades(a.id(), 10);
        assertEquals(2, trades.size());
        assertEquals("BUY", trades.get(0).decision());  // DESC: 最新在前

        assertEquals(0, new BigDecimal("819935").compareTo(store.cashOf(a.id())));
    }

    @Test
    void legacyJsonMigratesIdempotently(@TempDir Path dir) throws Exception {
        // 独立 db：迁移守卫（accounts 空才执行）才能在此触发
        Database freshDb = TestDbs.tempSqlite(dir);
        AccountStore migrated = null;
        AccountStore second = null;
        try {
            // 旧自选 + 旧持仓
            Path wl = dir.resolve("store/watchlist/cn.json");
            Files.createDirectories(wl.getParent());
            Files.writeString(wl, """
                {"market":"CN","stocks":["600519","000858"]}""");
            Files.writeString(dir.resolve("portfolio.json"),
                """
                {"cash":"900000","trades":[{"date":"2026-09-01","code":"600519","name":"贵州茅台",
                  "decision":"BUY","position":5,"price":"1260.00","shares":100,"fee":"35.00","reason":"旧"}],
                 "holdings":[{"code":"600519","name":"贵州茅台","shares":100,"costBasis":"1260.00"}]}""");

            migrated = new AccountStore(freshDb, dir, new AccountDbManager(dir.resolve("store/sqlite/accounts")));

            var def = migrated.account(AccountStore.DEFAULT_ID);
            assertEquals(Set.of("600519", "000858"), migrated.watchlist(AccountStore.DEFAULT_ID));
            assertTrue(migrated.universe().contains("600519"));
            assertEquals(0, new BigDecimal("900000").compareTo(def.cash()));
            assertEquals(1, migrated.holdings(AccountStore.DEFAULT_ID).size());
            assertEquals(1, migrated.trades(AccountStore.DEFAULT_ID, 10).size());

            // 旧文件已归档
            assertTrue(Files.exists(dir.resolve("store/watchlist/cn.json.bak-migrated")));
            assertTrue(Files.exists(dir.resolve("portfolio.json.bak-migrated")));
            assertFalse(Files.exists(wl));

            // 再建一个实例 = 幂等（账号库已存在不再迁移，也不重复灌）
            second = new AccountStore(freshDb, dir, new AccountDbManager(dir.resolve("store/sqlite/accounts")));
            assertEquals(Set.of("600519", "000858"), second.watchlist(AccountStore.DEFAULT_ID));
            assertEquals(1, second.accounts().stream().filter(a -> a.id().equals(AccountStore.DEFAULT_ID)).count());
        } finally {
            // Windows：@TempDir 删除前必须释放这些临时实例的 SQLite 句柄
            if (migrated != null) migrated.closeAccountDbs();
            if (second != null) second.closeAccountDbs();
            freshDb.close();
        }
    }
}
