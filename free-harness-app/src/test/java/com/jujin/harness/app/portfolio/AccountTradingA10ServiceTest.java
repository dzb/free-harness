package com.jujin.harness.app.portfolio;

import com.jujin.freeway.db.Database;
import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.db.AccountDbManager;
import com.jujin.harness.testkit.TestDbs;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** A10 交易账本/组合执行 P1 回归（服务层 + 并发 + 账本校验）。 */
class AccountTradingA10ServiceTest {

    @TempDir
    Path dir;

    private Database db;
    private AccountStore store;
    private KLineStore kline;
    private AccountTradingService svc;

    @BeforeEach
    void setUp() {
        db = TestDbs.tempSqlite(dir);
        store = new AccountStore(db, dir, new AccountDbManager(dir.resolve("accounts")));
        kline = new KLineStore(db, new AdjustmentFactorStore(db));
        svc = new AccountTradingService(store, kline, code -> null);
    }

    @AfterEach
    void tearDown() {
        if (store != null) store.closeAccountDbs();
        if (db != null) db.close();
    }

    private static DiagnosisResult result(String code, DiagnosisResult.Decision dec, int pct) {
        return new DiagnosisResult(code, "测试股", "2026-11-10",
            dec, new BigDecimal("60"), "test reason",
            List.of(), "", "", "", "", new BigDecimal(pct), null, "", "", "", "");
    }

    private void seedHolding(String account, String code, int shares, BigDecimal price,
                             BigDecimal cashAfter) {
        var lot = new AccountStore.Lot(0, code, "测试股", shares, price);
        store.recordTradeTx(account,
            new AccountStore.TradeRow("2026-11-10", code, "测试股", "BUY", 10, price, shares,
                BigDecimal.ZERO, "seed"),
            List.of(lot), cashAfter);
    }

    private int sharesOf(String account, String code) {
        return store.holdings(account).stream().filter(l -> l.code().equals(code))
            .mapToInt(AccountStore.Lot::shares).sum();
    }

    @Test
    void emptyAccountSellPosition50DoesNotBuyOrTrade() {
        String acct = "empty-sell";
        store.createAccount(acct, "value", new BigDecimal("100000"));
        var trade = svc.execute(acct, result("600000", DiagnosisResult.Decision.SELL, 50),
            new BigDecimal("10.00"), Market.CN);
        assertNull(trade, "空账户 SELL position=50 不得变成买入");
        assertTrue(store.holdings(acct).isEmpty(), "不得新增持仓");
        assertEquals(0, new BigDecimal("100000").compareTo(store.cashOf(acct)), "现金不变");
        assertTrue(store.trades(acct, 10).isEmpty(), "不得产生成交");
    }

    @Test
    void sellWithPosition50LiquidatesInsteadOfAdding() {
        String acct = "sell-clear";
        store.createAccount(acct, "value", new BigDecimal("1000000"));
        seedHolding(acct, "600000", 1000, new BigDecimal("10.00"), new BigDecimal("990000"));
        var trade = svc.execute(acct, result("600000", DiagnosisResult.Decision.SELL, 50),
            new BigDecimal("12.00"), Market.CN);
        assertNotNull(trade, "SELL 必须成交清仓");
        assertEquals(DiagnosisResult.Decision.SELL, trade.decision());
        assertEquals(1000, trade.shares(), "应卖出全部 1000 股而非加仓");
        assertEquals(0, sharesOf(acct, "600000"), "清仓后无持仓");
        assertTrue(store.cashOf(acct).compareTo(new BigDecimal("990000")) > 0,
            "卖出应增加现金而非扣款: " + store.cashOf(acct));
        var trades = store.trades(acct, 10);
        assertEquals(2, trades.size(), "seed + SELL 两笔");
        long sells = trades.stream().filter(t -> "SELL".equals(t.decision())).count();
        assertEquals(1, sells);
        assertTrue(trades.stream().anyMatch(t -> "SELL".equals(t.decision())
            && t.shares() == 1000));
    }

    @Test
    void starMarketRejectedWhenCashOnlyAffords199Shares() {
        String acct = "star-cash-199";
        store.createAccount(acct, "value", new BigDecimal("100000"));
        var trade = svc.execute(acct, result("688001", DiagnosisResult.Decision.BUY, 100),
            new BigDecimal("500.00"), Market.CN);
        assertNull(trade, "100,000 现金 @500 只够 199 股，低于科创板 200 股下限应拒绝");
        assertTrue(store.holdings(acct).isEmpty(), "不得留下 199 股持仓");
        assertEquals(0, new BigDecimal("100000").compareTo(store.cashOf(acct)), "现金不变");
        assertTrue(store.trades(acct, 10).isEmpty());
    }

    @Test
    void sellRejectedWhenFeeExceedsProceeds() {
        String acct = "penny-sell";
        store.createAccount(acct, "value", new BigDecimal("100000"));
        seedHolding(acct, "600001", 200, new BigDecimal("0.01"), new BigDecimal("99998"));
        var trade = svc.execute(acct, result("600001", DiagnosisResult.Decision.SELL, 0),
            new BigDecimal("0.01"), Market.CN);
        assertNull(trade, "0.01 元卖 200 股净额 2 元 < 最低费用 5 元，应拒绝");
        assertEquals(200, sharesOf(acct, "600001"), "持仓不得减少");
        assertEquals(1, store.trades(acct, 10).size(), "不得产生 SELL 成交");
        assertEquals(0, new BigDecimal("99998").compareTo(store.cashOf(acct)), "现金不变");
    }

    @Test
    void initialCashValidationRejectsNonPositivePrecisionAndUpperBound() {
        for (String bad : List.of("-5", "0", "0.001", "1000000000000.01", "1000000000001")) {
            var ex = assertThrows(IllegalArgumentException.class,
                () -> store.createAccount("bad-cash-" + bad.replaceAll("[^0-9a-z]", ""),
                    "value", new BigDecimal(bad)),
                "非法初始资金应抛 IAE: " + bad);
            assertNotNull(ex.getMessage());
        }
        var max = store.createAccount("max-cash", "value", new BigDecimal("1000000000000"));
        assertNotNull(max);
        assertEquals(0, new BigDecimal("1000000000000").compareTo(max.initialCash()));
    }

    @Test
    void recordTradeTxRejectsNegativeCashAndNonPositiveLots() {
        String acct = "tx-invalid";
        store.createAccount(acct, "value", new BigDecimal("100000"));
        var row = new AccountStore.TradeRow("2026-11-10", "600002", "测试股", "BUY", 10,
            new BigDecimal("10.00"), 100, BigDecimal.ZERO, "seed");
        var goodLot = new AccountStore.Lot(0, "600002", "测试股", 100, new BigDecimal("10.00"));
        assertThrows(IllegalArgumentException.class, () ->
            store.recordTradeTx(acct, row, List.of(goodLot), new BigDecimal("-0.01")),
            "negative cash 必须拒绝");
        assertThrows(IllegalArgumentException.class, () ->
            store.recordTradeTx(acct, row,
                List.of(new AccountStore.Lot(0, "600002", "测试股", 0, new BigDecimal("10.00"))),
                new BigDecimal("100000")), "0 股 lot 必须拒绝");
        assertThrows(IllegalArgumentException.class, () ->
            store.recordTradeTx(acct, row,
                List.of(new AccountStore.Lot(0, "600002", "测试股", -100, new BigDecimal("10.00"))),
                new BigDecimal("100000")), "负股数 lot 必须拒绝");
        assertThrows(IllegalArgumentException.class, () ->
            store.recordTradeTx("no-such-account", row, List.of(goodLot),
                new BigDecimal("100000")));
        assertTrue(store.holdings(acct).isEmpty(), "非法记录不得落任何持仓");
        assertTrue(store.trades(acct, 10).isEmpty(), "非法记录不得落成交");
        assertEquals(0, new BigDecimal("100000").compareTo(store.cashOf(acct)));
    }

    @Test
    void deleteAccountNormalizesWhitespaceForDefaultAndMissingThrows() {
        assertNotNull(store.account("default"), "新 store 应有 default 账户");
        store.deleteAccount(" default ");
        assertNull(store.account("default"), "delete(' default ') 应规范化删除 default");
        var ex = assertThrows(IllegalArgumentException.class,
            () -> store.deleteAccount(" no-such-account "));
        assertTrue(ex.getMessage() != null && !ex.getMessage().isBlank());
    }

    @Test
    void concurrentBuySameAccountTradesOnce() throws Exception {
        String acct = "concurrent-buy";
        store.createAccount(acct, "value", new BigDecimal("1000000"));
        seedHolding(acct, "600999", 100, new BigDecimal("10.00"), new BigDecimal("999000"));

        var firstEntered = new CountDownLatch(1);
        var releaseQuote = new CountDownLatch(1);
        var active = new AtomicInteger();
        var maxActive = new AtomicInteger();
        AccountTradingService.QuoteMark barrierMark = code -> {
            if ("600999".equals(code)) {
                int now = active.incrementAndGet();
                maxActive.accumulateAndGet(now, Math::max);
                firstEntered.countDown();
                try {
                    releaseQuote.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    active.decrementAndGet();
                }
            }
            return new BigDecimal("10.00");
        };
        var svc1 = new AccountTradingService(store, kline, barrierMark);
        var svc2 = new AccountTradingService(store, kline, barrierMark);
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var f1 = pool.submit(() -> {
                start.await();
                return svc1.execute(acct, result("600123", DiagnosisResult.Decision.BUY, 50),
                    new BigDecimal("10.00"), Market.CN);
            });
            var f2 = pool.submit(() -> {
                start.await();
                return svc2.execute(acct, result("600123", DiagnosisResult.Decision.BUY, 50),
                    new BigDecimal("10.00"), Market.CN);
            });
            start.countDown();
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS), "应有一个线程进入账户锁内估值");
            Thread.sleep(200);
            int maxWhileBlocked = maxActive.get();
            releaseQuote.countDown();
            var t1 = f1.get(10, TimeUnit.SECONDS);
            var t2 = f2.get(10, TimeUnit.SECONDS);
            assertEquals(1, maxWhileBlocked,
                "同账户 execute 必须串行（不得同时进入估值/读取旧现金）");
            assertEquals(1, (t1 != null ? 1 : 0) + (t2 != null ? 1 : 0),
                "并发同账户同 code 目标 50% 只能成交一次: t1=" + t1 + " t2=" + t2);
            var executed = t1 != null ? t1 : t2;
            var trades = store.trades(acct, 20);
            long buys = trades.stream().filter(t -> "600123".equals(t.code())
                && "BUY".equals(t.decision())).count();
            assertEquals(1, buys, "账本只能有一条 600123 买入: " + trades);
            assertEquals(executed.shares(), sharesOf(acct, "600123"),
                "持仓股数应与成交一致，无丢更新/重复");
            assertEquals(100, sharesOf(acct, "600999"), "其它持仓保持不变");
            BigDecimal expectedCash = new BigDecimal("999000").subtract(
                executed.price().multiply(BigDecimal.valueOf(executed.shares()))
                    .add(executed.fee()));
            assertEquals(0, expectedCash.compareTo(store.cashOf(acct)),
                "现金只应扣一次（无重复扣款）: expected=" + expectedCash
                    + " actual=" + store.cashOf(acct));
            assertTrue(store.cashOf(acct).signum() >= 0);
        } finally {
            releaseQuote.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDifferentAccountsDoNotBlockAndStayIsolated() throws Exception {
        String acctA = "lock-acct-a";
        String acctB = "lock-acct-b";
        store.createAccount(acctA, "value", new BigDecimal("1000000"));
        store.createAccount(acctB, "value", new BigDecimal("1000000"));
        seedHolding(acctA, "600999", 100, new BigDecimal("10.00"), new BigDecimal("999000"));

        var blockEntered = new CountDownLatch(1);
        var releaseBlock = new CountDownLatch(1);
        AccountTradingService.QuoteMark mark = code -> {
            if ("600999".equals(code)) {
                blockEntered.countDown();
                try {
                    releaseBlock.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return new BigDecimal("10.00");
        };
        var svcA = new AccountTradingService(store, kline, mark);
        var svcB = new AccountTradingService(store, kline, mark);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var fA = pool.submit(() -> svcA.execute(acctA,
                result("600123", DiagnosisResult.Decision.BUY, 50),
                new BigDecimal("10.00"), Market.CN));
            assertTrue(blockEntered.await(5, TimeUnit.SECONDS), "账户 A 应持锁阻塞在估值");

            var fB = pool.submit(() -> svcB.execute(acctB,
                result("600124", DiagnosisResult.Decision.BUY, 50),
                new BigDecimal("10.00"), Market.CN));
            var tradeB = assertDoesNotThrow(() -> fB.get(2, TimeUnit.SECONDS),
                "账户 B 不应被账户 A 的锁阻塞");
            assertNotNull(tradeB, "账户 B 应在 A 阻塞期间正常成交");
            assertEquals("600124", tradeB.code());
            assertTrue(store.holdings(acctB).stream().anyMatch(l -> "600124".equals(l.code())),
                "B 持仓已落账");
            assertTrue(store.holdings(acctB).stream().noneMatch(l -> "600999".equals(l.code())),
                "B 不得混入 A 的持仓");

            releaseBlock.countDown();
            var tradeA = fA.get(10, TimeUnit.SECONDS);
            assertNotNull(tradeA, "放行后账户 A 应成交");
            assertEquals("600123", tradeA.code());

            var codesA = store.holdings(acctA).stream().map(AccountStore.Lot::code)
                .collect(java.util.stream.Collectors.toSet());
            var codesB = store.holdings(acctB).stream().map(AccountStore.Lot::code)
                .collect(java.util.stream.Collectors.toSet());
            assertEquals(Set.of("600999", "600123"), codesA, "A 持仓隔离");
            assertEquals(Set.of("600124"), codesB, "B 持仓隔离");
            assertTrue(store.trades(acctA, 20).stream().noneMatch(t -> "600124".equals(t.code())));
            assertTrue(store.trades(acctB, 20).stream().allMatch(t -> "600124".equals(t.code())));
            assertEquals(0, new BigDecimal("1000000").compareTo(store.account(acctB).initialCash()));
            assertTrue(store.cashOf(acctA).compareTo(store.cashOf(acctB)) != 0,
                "两账户现金应独立变化");
        } finally {
            releaseBlock.countDown();
            pool.shutdownNow();
        }
    }
}
