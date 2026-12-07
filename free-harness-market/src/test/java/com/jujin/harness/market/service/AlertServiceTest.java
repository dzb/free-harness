package com.jujin.harness.market.service;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockQuote;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.store.db.AccountDbManager;
import com.jujin.harness.testkit.TestDbs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 价格预警：旧 JSON 迁移、账户域读写、触发后不重复。 */
class AlertServiceTest {

    private com.jujin.freeway.db.Database db;
    private AccountStore accounts;
    private Path root;

    @BeforeEach
    void setUp(@TempDir Path dir) {
        root = dir;
        db = TestDbs.tempSqlite(dir);
        accounts = new AccountStore(db, dir, new AccountDbManager(dir.resolve("accounts")));
    }

    @AfterEach
    void tearDown() {
        // Windows：@TempDir 删除前必须释放账号库句柄
        if (accounts != null) accounts.closeAccountDbs();
        if (db != null) db.close();
    }

    @Test
    void migratesLegacyJsonToDefaultAccount() throws Exception {
        Files.writeString(root.resolve("alerts.json"), """
            [{"code":"600519","name":"贵州茅台","target":"1500","direction":"below","triggered":false}]
            """, StandardCharsets.UTF_8);
        var alerts = new AlertService(root, accounts);
        var list = alerts.list();
        assertEquals(1, list.size());
        assertEquals("600519", list.get(0).code());
        assertEquals(0, new BigDecimal("1500").compareTo(list.get(0).targetPrice()));
        assertTrue(Files.exists(root.resolve("alerts.json.bak-migrated")), "旧文件改名归档");
        assertFalse(Files.exists(root.resolve("alerts.json")));
    }

    @Test
    void legacyDuplicateConflictingTargetsAreSkipped() throws Exception {
        Files.writeString(root.resolve("alerts.json"), """
            [{"code":"000538","name":"云南白药","target":"46","direction":"below","triggered":false},
             {"code":"000538","name":"云南白药","target":"27","direction":"below","triggered":false},
             {"code":"600519","name":"贵州茅台","target":"1500","direction":"below","triggered":false}]
            """, StandardCharsets.UTF_8);
        var alerts = new AlertService(root, accounts);
        var list = alerts.list();
        assertEquals(1, list.size(), "歧义代码不能 last-win 留下错误目标");
        assertEquals("600519", list.get(0).code());
    }

    @Test
    void checkTriggersOnceAndPersists() {
        var alerts = new AlertService(root, accounts);
        alerts.add("600519", "贵州茅台", new BigDecimal("1500"), "below");
        AlertService.QuoteLookup lookup = code -> quote(code, new BigDecimal("1400"));

        var first = alerts.check(lookup);
        assertEquals(1, first.size());
        assertTrue(first.get(0).triggered());
        assertTrue(alerts.list().get(0).triggered(), "触发状态落账户库");
        assertTrue(alerts.check(lookup).isEmpty(), "已触发不重复");
    }

    @Test
    void removeIsAccountScoped() {
        var a = accounts.createAccount("另一个账户", "value", null);
        var alerts = new AlertService(root, accounts);
        alerts.add(AccountStore.DEFAULT_ID, "600519", "贵州茅台", new BigDecimal("1500"), "below");
        alerts.add(a.id(), "600519", "贵州茅台", new BigDecimal("1600"), "above");
        alerts.remove(a.id(), "600519");
        assertEquals(1, alerts.list().size());
        assertEquals(0, new BigDecimal("1500").compareTo(alerts.list().get(0).targetPrice()));
    }

    private static StockQuote quote(String code, BigDecimal price) {
        return new StockQuote(code, "贵州茅台", Market.CN, price, null, null, null, null,
            0L, null, null, null, null, null, null, null, null, null, null, null,
            0, null, null, null, null, null);
    }
}
