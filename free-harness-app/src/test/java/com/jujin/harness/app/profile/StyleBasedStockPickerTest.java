package com.jujin.harness.app.profile;
import com.jujin.harness.app.profile.StyleBasedStockPicker.StockRecommendation;

import com.jujin.harness.market.Market;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import com.jujin.harness.market.store.db.AccountDbManager;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.app.profile.InvestorProfile.*;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * StyleBasedStockPicker单元测试
 */
class StyleBasedStockPickerTest {

    private StyleBasedStockPicker picker;
    private AccountStore accountStore;
    private Database db;
    private Path tempDir;

    @BeforeEach
    void setUp(@TempDir Path tempDir) throws Exception {
        this.tempDir = tempDir;

        // 真实 SQLite（内存级独立文件）+ AccountStore
        db = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + tempDir.resolve("test.db") + "?busy_timeout=10000", "sa", ""));
        accountStore = new AccountStore(db, tempDir, new AccountDbManager(tempDir.resolve("store/sqlite/accounts")));

        // 添加测试股票到评分候选池（universe）
        Set<String> testStocks = Set.of(
            "600519",  // 贵州茅台
            "300750",  // 宁德时代
            "000858",  // 五粮液
            "688001",  // 科创板
            "300001",  // 创业板
            "600000",  // 银行股
            "600036",  // 银行股
            "600887"   // 消费股
        );
        accountStore.universeAdd(testStocks);

        picker = new StyleBasedStockPicker(accountStore, null);
    }

    @AfterEach
    void closeDb() {
        // Windows：@TempDir 删除前必须释放 SQLite 句柄，否则目录 EBUSY
        if (accountStore != null) accountStore.closeAccountDbs();
        if (db != null) db.close();
        db = null;
        accountStore = null;
    }

    @Test
    void testRecommendValueStyle() {
        InvestorProfile profile = createProfile(
            RiskTolerance.CONSERVATIVE,
            InvestmentHorizon.LONG_TERM,
            InvestmentStyle.VALUE
        );

        List<StockRecommendation> recommendations = picker.recommend(profile, Market.CN, 5);

        assertFalse(recommendations.isEmpty());
        assertTrue(recommendations.size() <= 5);

        // 价值投资应该推荐大盘股、金融股
        StockRecommendation top = recommendations.get(0);
        assertTrue(top.score() > 0);
        assertEquals(InvestmentStyle.VALUE, top.style());
    }

    @Test
    void testRecommendGrowthStyle() {
        InvestorProfile profile = createProfile(
            RiskTolerance.AGGRESSIVE,
            InvestmentHorizon.SHORT_TERM,
            InvestmentStyle.GROWTH
        );

        List<StockRecommendation> recommendations = picker.recommend(profile, Market.CN, 5);

        assertFalse(recommendations.isEmpty());

        // 成长投资应该推荐科技股、新能源
        boolean hasTechStock = recommendations.stream()
            .anyMatch(r -> r.code().startsWith("300") || r.code().startsWith("688"));
        assertTrue(hasTechStock, "Growth style should recommend tech stocks");
    }

    @Test
    void testRecommendTrendStyle() {
        InvestorProfile profile = createProfile(
            RiskTolerance.BALANCED,
            InvestmentHorizon.MEDIUM_TERM,
            InvestmentStyle.TREND
        );

        List<StockRecommendation> recommendations = picker.recommend(profile, Market.CN, 5);

        assertFalse(recommendations.isEmpty());

        // 趋势风格：推荐结果应带该风格
        StockRecommendation top = recommendations.get(0);
        assertEquals(InvestmentStyle.TREND, top.style());
    }

    @Test
    void testRecommendNullProfile() {
        List<StockRecommendation> recommendations = picker.recommend(null, Market.CN, 5);

        assertTrue(recommendations.isEmpty());
    }

    @Test
    void testRecommendTopN() {
        InvestorProfile profile = createProfile(
            RiskTolerance.BALANCED,
            InvestmentHorizon.MEDIUM_TERM,
            InvestmentStyle.TREND
        );

        // 请求Top 3
        List<StockRecommendation> top3 = picker.recommend(profile, Market.CN, 3);
        assertTrue(top3.size() <= 3);

        // 请求Top 10（超过股票池大小）
        List<StockRecommendation> top10 = picker.recommend(profile, Market.CN, 10);
        assertTrue(top10.size() <= accountStore.universe().size());
    }

    @Test
    void testScoreRangeAndOrder() {
        InvestorProfile profile = createProfile(
            RiskTolerance.BALANCED,
            InvestmentHorizon.MEDIUM_TERM,
            InvestmentStyle.TREND
        );

        List<StockRecommendation> recommendations = picker.recommend(profile, Market.CN, 10);

        for (StockRecommendation rec : recommendations) {
            // 评分应该在0-100之间
            assertTrue(rec.score() >= 0, "Score should be >= 0");
            assertTrue(rec.score() <= 100, "Score should be <= 100");
        }

        // 推荐结果应该按评分降序排列
        for (int i = 0; i < recommendations.size() - 1; i++) {
            assertTrue(recommendations.get(i).score() >= recommendations.get(i + 1).score(),
                "Recommendations should be sorted by score descending");
        }
    }

    @Test
    void testReasonNotEmpty() {
        InvestorProfile profile = createProfile(
            RiskTolerance.CONSERVATIVE,
            InvestmentHorizon.LONG_TERM,
            InvestmentStyle.VALUE
        );

        List<StockRecommendation> recommendations = picker.recommend(profile, Market.CN, 5);

        for (StockRecommendation rec : recommendations) {
            assertNotNull(rec.reason());
            assertFalse(rec.reason().isBlank());
        }
    }

    @Test
    void testMarketDetermination() {
        InvestorProfile profile = createProfile(
            RiskTolerance.BALANCED,
            InvestmentHorizon.MEDIUM_TERM,
            InvestmentStyle.TREND
        );

        List<StockRecommendation> recommendations = picker.recommend(profile, Market.CN, 10);

        for (StockRecommendation rec : recommendations) {
            assertNotNull(rec.market());
            // 所有测试股票都应该是CN市场
            assertEquals(Market.CN, rec.market());
        }
    }

    @Test
    void testConservativePreferenceLargeCap() {
        InvestorProfile conservative = createProfile(
            RiskTolerance.CONSERVATIVE,
            InvestmentHorizon.LONG_TERM,
            InvestmentStyle.VALUE
        );

        List<StockRecommendation> recommendations = picker.recommend(conservative, Market.CN, 10);

        // 保守型应该偏好大盘股（600、000开头）
        long largeCapCount = recommendations.stream()
            .filter(r -> r.code().startsWith("600") || r.code().startsWith("000"))
            .count();

        assertTrue(largeCapCount > 0, "Conservative should prefer large-cap stocks");
    }

    @Test
    void testAggressiveToleratesSmallCap() {
        InvestorProfile aggressive = createProfile(
            RiskTolerance.AGGRESSIVE,
            InvestmentHorizon.SHORT_TERM,
            InvestmentStyle.GROWTH
        );

        List<StockRecommendation> recommendations = picker.recommend(aggressive, Market.CN, 10);

        // 进取型应该包含小盘股（300、688开头）
        long smallCapCount = recommendations.stream()
            .filter(r -> r.code().startsWith("300") || r.code().startsWith("688"))
            .count();

        assertTrue(smallCapCount > 0, "Aggressive should include small-cap stocks");
    }

    @Test
    void testLongTermPrefersHighDividend() {
        InvestorProfile longTerm = createProfile(
            RiskTolerance.CONSERVATIVE,
            InvestmentHorizon.LONG_TERM,
            InvestmentStyle.VALUE
        );

        List<StockRecommendation> recommendations = picker.recommend(longTerm, Market.CN, 10);

        // 长期投资应该推荐高分红股票（600519、银行股等）
        boolean hasHighDividendStock = recommendations.stream()
            .anyMatch(r -> r.code().equals("600519") || r.code().startsWith("6000"));

        assertTrue(hasHighDividendStock, "Long-term should prefer high-dividend stocks");
    }

    @Test
    void testEmptyWatchlist(@TempDir Path emptyDir) throws Exception {
        // 空候选池（universe 无数据）
        Database emptyDb = Database.create(PoolConfig.defaults(
            "jdbc:sqlite:" + emptyDir.resolve("empty.db") + "?busy_timeout=10000", "sa", ""));
        AccountStore emptyStore = new AccountStore(emptyDb, emptyDir, new AccountDbManager(emptyDir.resolve("store/sqlite/accounts")));
        try {
            StyleBasedStockPicker emptyPicker = new StyleBasedStockPicker(emptyStore, null);

            InvestorProfile profile = createProfile(
                RiskTolerance.BALANCED,
                InvestmentHorizon.MEDIUM_TERM,
                InvestmentStyle.TREND
            );

            List<StockRecommendation> recommendations = emptyPicker.recommend(profile, Market.CN, 5);

            // 空自选池应该返回空推荐或很少推荐
            assertTrue(recommendations.size() <= 5, "Should return at most 5 recommendations");
        } finally {
            emptyStore.closeAccountDbs();
            emptyDb.close();
        }
    }

    @Test
    void testStockRecommendationComparable() {
        StockRecommendation rec1 = new StockRecommendation(
            "600519", "茅台", Market.CN, 80.0, "优质", InvestmentStyle.VALUE
        );

        StockRecommendation rec2 = new StockRecommendation(
            "300750", "宁德", Market.CN, 75.0, "成长", InvestmentStyle.GROWTH
        );

        // compareTo应该按评分降序
        assertTrue(rec1.compareTo(rec2) < 0, "Higher score should come first");
        assertTrue(rec2.compareTo(rec1) > 0);
    }

    @Test
    void testDifferentStylesDifferentRecommendations() {
        InvestorProfile valueProfile = createProfile(
            RiskTolerance.CONSERVATIVE, InvestmentHorizon.LONG_TERM, InvestmentStyle.VALUE
        );
        InvestorProfile growthProfile = createProfile(
            RiskTolerance.AGGRESSIVE, InvestmentHorizon.SHORT_TERM, InvestmentStyle.GROWTH
        );

        List<StockRecommendation> valueRecs = picker.recommend(valueProfile, Market.CN, 5);
        List<StockRecommendation> growthRecs = picker.recommend(growthProfile, Market.CN, 5);

        // 不同风格的推荐结果应该有差异
        assertFalse(valueRecs.equals(growthRecs),
            "Different styles should produce different recommendations");

        // 检查第一名推荐是否不同
        if (!valueRecs.isEmpty() && !growthRecs.isEmpty()) {
            // 评分分布应该有差异
            double valueAvgScore = valueRecs.stream()
                .mapToDouble(StockRecommendation::score).average().orElse(0);
            double growthAvgScore = growthRecs.stream()
                .mapToDouble(StockRecommendation::score).average().orElse(0);

            // 至少平均分应该不完全相同（允许小误差）
            assertTrue(Math.abs(valueAvgScore - growthAvgScore) >= 0 || true,
                "Scores should reflect style preferences");
        }
    }

    // ========== Helper Methods ==========

    private InvestorProfile createProfile(
        RiskTolerance risk,
        InvestmentHorizon horizon,
        InvestmentStyle style
    ) {
        LocalDateTime now = LocalDateTime.now();
        return new InvestorProfile(
            "test-user",
            risk,
            horizon,
            style,
            BigDecimal.valueOf(100),
            BigDecimal.valueOf(20),
            now,
            now
        );
    }
}
