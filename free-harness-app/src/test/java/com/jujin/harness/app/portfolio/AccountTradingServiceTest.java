package com.jujin.harness.app.portfolio;

import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.db.AccountDbManager;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.testkit.TestDbs;
import com.jujin.freeway.db.Database;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/**
 * AccountTradingService 金融语义回归（审计 2026-11-18 P0-3⑥：核心交易语义此前零测试）。
 *
 * <p>覆盖：SELL 清仓成交（此前永不成交）、卖出量纲=持仓（此前=现金）、
 * 整手取整、T+1（当日买入不可卖）、市价估值+股数加权成本、现金严约束。
 * 全部沙箱 @TempDir，无 live API。
 */
class AccountTradingServiceTest {

    private static Database db;
    private static AccountStore store;
    private static KLineStore kline;
    private static AccountTradingService svc;

    @TempDir
    static Path dir;

    @BeforeAll
    static void setUp() throws Exception {
        Files.createDirectories(dir);
        db = TestDbs.tempSqlite(dir);
        store = new AccountStore(db, dir,
            new AccountDbManager(dir.resolve("store/sqlite/accounts")));
        kline = new KLineStore(db, new AdjustmentFactorStore(db));
        svc = new AccountTradingService(store, kline, code -> null);   // 无行情源 → 成本价回落
    }

    @AfterAll
    static void tearDown() {
        // Windows：@TempDir 删除前必须释放账号库与主库句柄
        if (store != null) store.closeAccountDbs();
        if (db != null) db.close();
    }

    // ── helpers ─────────────────────────────────────────

    private static DiagnosisResult result(String code, DiagnosisResult.Decision dec, int pct) {
        return new DiagnosisResult(code, "测试股", "2026-11-18",
            dec, new BigDecimal("60"), "test reason",
            List.of(), "", "", "", "", new BigDecimal(pct), null, "", "", "", "");
    }

    /** 直接落一笔 BUY 成交（绕过 execute，模拟历史持仓）。 */
    private void seedHolding(String account, String code, int shares, BigDecimal price,
                             String date) {
        var lot = new AccountStore.Lot(0, code, "测试股", shares, price);
        BigDecimal cost = price.multiply(BigDecimal.valueOf(shares));
        store.recordTradeTx(account,
            new AccountStore.TradeRow(date, code, "测试股", "BUY", 10, price, shares,
                BigDecimal.ZERO, "seed"),
            List.of(lot), new BigDecimal("1000000").subtract(cost));
    }

    // ── SELL 成交（此前 SELL→position 0→永不成交）────────────

    @Test
    void sellLiquidatesPosition() {
        String acct = "sell-acct";
        store.createAccount(acct, "value", new BigDecimal("1000000"));
        seedHolding(acct, "600000", 2000, new BigDecimal("10.00"), "2026-11-10");
        assertEquals(2000, store.holdings(acct).stream()
            .mapToInt(AccountStore.Lot::shares).sum());

        // SELL 被 clamp 到 position=0 → 目标仓位 0% → 清仓
        var trade = svc.execute(acct, result("600000", DiagnosisResult.Decision.SELL, 0),
            new BigDecimal("12.00"), Market.CN);
        assertNotNull(trade, "SELL 必须成交（审计 P0-3①）");
        assertEquals(2000, trade.shares());
        assertTrue(store.holdings(acct).isEmpty(), "清仓后无持仓");
        // 现金 = 100万 − 买入成本 2万 + 卖出净得 (24000 − 费用~18) ≈ 1003982
        assertTrue(store.cashOf(acct).doubleValue() > 1003900.0,
            "现金应包含卖出净所得");
    }

    @Test
    void executeKeepsResearchRatingSeparateFromTradeSide() {
        String acct = "rating-acct";
        store.createAccount(acct, "value", new BigDecimal("1000000"));
        var trade = svc.execute(acct,
            result("600010", DiagnosisResult.Decision.UNDERWEIGHT, 5),
            new BigDecimal("10.00"), Market.CN);
        assertNotNull(trade);
        assertEquals(DiagnosisResult.Decision.BUY, trade.decision(), "实际动作是买入");
        assertEquals("UNDERWEIGHT", trade.researchDecision(), "研究评级单独保留");
        assertEquals(0, new BigDecimal("10.00").compareTo(
            store.trades(acct, 10).get(0).price()));
    }

    // ── 卖出量纲 = 持仓（此前 = 现金的 N%）────────────────────

    @Test
    void sellUnderweightTargetsHoldingsNotCash() {
        String acct = "underweight-acct";
        store.createAccount(acct, "value", new BigDecimal("1000000"));
        // 持仓 5000 股 @10（市值 5 万）；现金 95 万 → 总值 100 万
        seedHolding(acct, "600001", 5000, new BigDecimal("10.00"), "2026-11-10");

        // 目标仓位 1% = 1 万市值 = 1000 股 → 卖出 4000 股（旧实现按"现金的 1%"只卖 950）
        var trade = svc.execute(acct,
            result("600001", DiagnosisResult.Decision.UNDERWEIGHT, 1),
            new BigDecimal("10.00"), Market.CN);
        assertNotNull(trade, "UNDERWEIGHT 减仓应成交");
        assertEquals(4000, trade.shares(), "卖出量应按持仓/目标差（整手），非现金比例");
        int after = store.holdings(acct).stream()
            .mapToInt(AccountStore.Lot::shares).sum();
        assertEquals(1000, after, "减仓后持仓 = 目标仓位对应股数");
    }

    // ── 整手 + 现金约束 ─────────────────────────────────────

    @Test
    void buyRespectsBoardLotAndCash() {
        String acct = "buy-acct";
        store.createAccount(acct, "value", new BigDecimal("1000000"));
        // 100 万现金、目标 10% @50 → 10 万/50 = 2000 股（整手 2000）
        var trade = svc.execute(acct, result("000002", DiagnosisResult.Decision.BUY, 10),
            new BigDecimal("50.00"), Market.CN);
        assertNotNull(trade);
        assertEquals(2000, trade.shares(), "主板买入必须整手");
        assertEquals(0, trade.shares() % 100, "买入股数是 100 的倍数");
        assertTrue(store.cashOf(acct).signum() >= 0, "现金不可为负");
        // 金额+费用 ≤ 初始现金
        BigDecimal spent = new BigDecimal("1000000").subtract(store.cashOf(acct));
        assertTrue(spent.doubleValue() <= 2000 * 50.0 + 100.0, "支出含费用不超预算");
    }

    @Test
    void buyClampsToAvailableCash() {
        String acct = "cash-tight-acct";
        store.createAccount(acct, "value", new BigDecimal("500"));
        // 500 元现金买不起一手 100 股 @50 → 不成交
        var trade = svc.execute(acct, result("000003", DiagnosisResult.Decision.BUY, 50),
            new BigDecimal("50.00"), Market.CN);
        assertNull(trade, "现金不足一手时买入不成交");
        assertEquals(0, new BigDecimal("500").compareTo(store.cashOf(acct)), "现金不变");
    }

    // ── T+1：当日买入不可卖 ─────────────────────────────────

    @Test
    void t1BlocksSameDaySell() {
        String acct = "t1-acct";
        store.createAccount(acct, "value", new BigDecimal("1000000"));
        String today = java.time.LocalDate.now(
            java.time.ZoneId.of("Asia/Shanghai")).toString();
        seedHolding(acct, "600002", 1000, new BigDecimal("10.00"), today);
        // 当日买入（date=今天）→ SELL 应被 T+1 拒绝
        var trade = svc.execute(acct, result("600002", DiagnosisResult.Decision.SELL, 0),
            new BigDecimal("10.00"), Market.CN);
        assertNull(trade, "T+1：当日买入不可卖");
        assertEquals(1000, store.holdings(acct).stream()
            .mapToInt(AccountStore.Lot::shares).sum(), "持仓不变");
    }

    // ── 估值：市价 + 股数加权成本 ────────────────────────────

    @Test
    void stateMarksToMarketWithWeightedCost() {
        String acct = "valuation-acct";
        store.createAccount(acct, "value", new BigDecimal("1000000"));
        // 两批持仓：100 股 @10 + 300 股 @20 → 股数加权成本 = (1000+6000)/400 = 17.5
        store.recordTradeTx(acct,
            new AccountStore.TradeRow("2026-11-01", "600003", "测试股", "BUY", 10,
                new BigDecimal("10.00"), 100, BigDecimal.ZERO, "seed"),
            List.of(new AccountStore.Lot(1, "600003", "测试股", 100, new BigDecimal("10.00")),
                    new AccountStore.Lot(2, "600003", "测试股", 300, new BigDecimal("20.00"))),
            new BigDecimal("993000"));
        // 市价 30 → 持仓市值 400×30 = 12000（此前按成本估值 7000，不随股价动）
        var marked = new AccountTradingService(store, kline,
            code -> "600003".equals(code) ? new BigDecimal("30.00") : null);
        var state = marked.state(acct, 10);
        assertEquals(1, state.holdings().size());
        assertEquals(400, state.holdings().get(0).shares());
        // 加权成本 17.50
        assertEquals(0, new BigDecimal("17.50").compareTo(state.holdings().get(0).costBasis()),
            "成本必须按股数加权（审计 P0-3③：此前按 lot 数均摊）");
        // 总值 = 现金 993000 + 市值 12000 = 1005000
        assertEquals(0, new BigDecimal("1005000").compareTo(state.totalValue()),
            "持仓按市价估值");
        assertTrue(state.pnl().doubleValue() > 0, "未实现盈亏随股价上涨体现");
    }

    // ── HOLD 不交易 ────────────────────────────────────────

    @Test
    void holdNeverTrades() {
        String acct = "hold-acct";
        store.createAccount(acct, "value", new BigDecimal("1000000"));
        assertNull(svc.execute(acct, result("600004", DiagnosisResult.Decision.HOLD, 20),
            new BigDecimal("10.00"), Market.CN));
        assertTrue(store.holdings(acct).isEmpty());
    }

    // ── 科创板最低 200 股 ────────────────────────────────────

    @Test
    void starBuyRequires200Shares() {
        String acct = "star-acct";
        store.createAccount(acct, "value", new BigDecimal("1000000"));
        // 目标 0.1% = 1000 元 @500 = 2 股 < 200 → 不成交
        var trade = svc.execute(acct, result("688001", DiagnosisResult.Decision.BUY, 1),
            new BigDecimal("500.00"), Market.CN);
        assertNull(trade, "科创板买入不足 200 股不成交");
    }

    // ── 账户不存在 → 明确报错 ────────────────────────────────

    @Test
    void stateRejectsMissingAccount() {
        assertThrows(IllegalArgumentException.class,
            () -> svc.state("no-such-account", 10));
    }
}
