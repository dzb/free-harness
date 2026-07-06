package com.jujin.agent.profile;

import com.jujin.agent.profile.InvestorProfile.*;
import com.jujin.agent.profile.ProfileGuidanceAgent.GuidanceResponse;
import com.jujin.freeway.ioc.Freeway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ProfileGuidanceAgent单元测试
 */
class ProfileGuidanceAgentTest {

    private ProfileStore store;
    private ProfileGuidanceAgent agent;

    @BeforeEach
    void setUp(@TempDir Path tempDir) {
        var container = Freeway.create(binder -> {
            binder.bind(Path.class).id("appDir").to(tempDir);
            binder.bind(ProfileStore.class).to(ProfileStore.class);
        });

        store = container.get(ProfileStore.class);
        agent = new ProfileGuidanceAgent(store);
    }

    @Test
    void testStartGuidance() {
        var response = agent.startGuidance("test-user");

        assertInstanceOf(GuidanceResponse.Question.class, response);
        var question = (GuidanceResponse.Question) response;

        assertEquals(ConversationSession.Step.RISK_TOLERANCE, question.step());
        assertTrue(question.question().contains("风险"));
        assertEquals(3, question.options().size());
    }

    @Test
    void testCompleteGuidanceFlow() {
        String userId = "test-user";

        // Step 1: 开始
        var response1 = agent.startGuidance(userId);
        assertInstanceOf(GuidanceResponse.Question.class, response1);

        // Step 2: 回答风险承受能力
        var response2 = agent.handleAnswer(userId, "A");  // 保守型
        assertInstanceOf(GuidanceResponse.Question.class, response2);
        var q2 = (GuidanceResponse.Question) response2;
        assertEquals(ConversationSession.Step.INVESTMENT_HORIZON, q2.step());

        // Step 3: 回答投资期限
        var response3 = agent.handleAnswer(userId, "C");  // 长期
        assertInstanceOf(GuidanceResponse.Question.class, response3);
        var q3 = (GuidanceResponse.Question) response3;
        assertEquals(ConversationSession.Step.INVESTMENT_STYLE, q3.step());

        // Step 4: 接受推荐风格
        var response4 = agent.handleAnswer(userId, "A");  // 接受推荐
        assertInstanceOf(GuidanceResponse.InputRequired.class, response4);
        var input = (GuidanceResponse.InputRequired) response4;
        assertEquals(ConversationSession.Step.CAPITAL_SIZE, input.step());

        // Step 5: 输入资金
        var response5 = agent.handleAnswer(userId, "100");
        assertInstanceOf(GuidanceResponse.Confirmation.class, response5);
        var confirmation = (GuidanceResponse.Confirmation) response5;

        // 验证画像
        InvestorProfile profile = confirmation.profile();
        assertEquals(RiskTolerance.CONSERVATIVE, profile.riskTolerance());
        assertEquals(InvestmentHorizon.LONG_TERM, profile.horizon());
        assertEquals(InvestmentStyle.VALUE, profile.style());  // 保守+长期 → 价值投资
        assertEquals(0, BigDecimal.valueOf(100).compareTo(profile.totalCapital()));

        // Step 6: 确认保存
        var response6 = agent.confirmProfile(userId);
        assertInstanceOf(GuidanceResponse.Complete.class, response6);

        // 验证已保存
        assertTrue(store.exists(userId));
        var loaded = store.load(userId).orElseThrow();
        assertEquals(profile.userId(), loaded.userId());
    }

    @Test
    void testStyleRecommendation() {
        String userId = "test-user-2";

        agent.startGuidance(userId);
        agent.handleAnswer(userId, "C");  // 进取型
        agent.handleAnswer(userId, "A");  // 短期
        var response = agent.handleAnswer(userId, "A");  // 接受推荐

        // 输入资金
        agent.handleAnswer(userId, "200");
        var confirmation = agent.confirmProfile(userId);

        var profile = ((GuidanceResponse.Complete) confirmation).profile();

        // 进取+短期 → 成长投资
        assertEquals(InvestmentStyle.GROWTH, profile.style());
    }

    @Test
    void testInvalidInput() {
        String userId = "test-user-3";

        agent.startGuidance(userId);

        // 无效输入
        var response = agent.handleAnswer(userId, "X");
        assertInstanceOf(GuidanceResponse.Clarification.class, response);
        var clarification = (GuidanceResponse.Clarification) response;
        assertTrue(clarification.message().contains("A、B或C"));
    }

    @Test
    void testEmptyInput() {
        String userId = "test-user-4";

        agent.startGuidance(userId);

        var response = agent.handleAnswer(userId, "");
        assertInstanceOf(GuidanceResponse.Clarification.class, response);
    }

    @Test
    void testInvalidCapital() {
        String userId = "test-user-5";

        agent.startGuidance(userId);
        agent.handleAnswer(userId, "B");  // 稳健型
        agent.handleAnswer(userId, "B");  // 中期
        agent.handleAnswer(userId, "A");  // 接受推荐

        // 负数资金
        var response1 = agent.handleAnswer(userId, "-100");
        assertInstanceOf(GuidanceResponse.Clarification.class, response1);

        // 非数字
        var response2 = agent.handleAnswer(userId, "abc");
        assertInstanceOf(GuidanceResponse.Clarification.class, response2);

        // 过大金额
        var response3 = agent.handleAnswer(userId, "99999");
        assertInstanceOf(GuidanceResponse.Clarification.class, response3);
    }

    @Test
    void testExistingProfile() {
        String userId = "existing-user";

        // 先创建一个画像
        InvestorProfile existing = InvestorProfile.createDefault(userId);
        store.save(existing);

        // 再次开始引导
        var response = agent.startGuidance(userId);
        assertInstanceOf(GuidanceResponse.ExistingProfile.class, response);

        var existingResponse = (GuidanceResponse.ExistingProfile) response;
        assertEquals(userId, existingResponse.profile().userId());
    }

    @Test
    void testSessionExpiry() {
        String userId = "expired-user";

        // 尝试在没有启动会话的情况下回答
        var response = agent.handleAnswer(userId, "A");
        assertInstanceOf(GuidanceResponse.Error.class, response);

        var error = (GuidanceResponse.Error) response;
        assertTrue(error.message().contains("会话"));
    }

    @Test
    void testMaxSinglePosition() {
        String userId = "position-test";

        agent.startGuidance(userId);
        agent.handleAnswer(userId, "A");  // 保守
        agent.handleAnswer(userId, "C");  // 长期
        agent.handleAnswer(userId, "A");  // 接受推荐
        agent.handleAnswer(userId, "500"); // 500万

        var response = agent.confirmProfile(userId);
        var profile = ((GuidanceResponse.Complete) response).profile();

        // 单笔最大投资 = 总资金 * 20%
        assertEquals(0, BigDecimal.valueOf(100).compareTo(profile.maxSinglePosition()));
    }

    @Test
    void testRiskBudget() {
        InvestorProfile profile = InvestorProfile.createDefault("test");

        // 风险预算 = 总资金 * 80%
        BigDecimal riskBudget = profile.riskBudget();
        assertEquals(0, BigDecimal.valueOf(80).compareTo(riskBudget));
    }

    @Test
    void testMaxPositionRatio() {
        InvestorProfile conservative = new InvestorProfile(
            "test", RiskTolerance.CONSERVATIVE, InvestmentHorizon.LONG_TERM,
            InvestmentStyle.VALUE, BigDecimal.valueOf(100), BigDecimal.valueOf(20),
            null, null
        );
        assertEquals(0.15, conservative.maxPositionRatio());

        InvestorProfile balanced = new InvestorProfile(
            "test", RiskTolerance.BALANCED, InvestmentHorizon.MEDIUM_TERM,
            InvestmentStyle.BALANCED, BigDecimal.valueOf(100), BigDecimal.valueOf(20),
            null, null
        );
        assertEquals(0.20, balanced.maxPositionRatio());

        InvestorProfile aggressive = new InvestorProfile(
            "test", RiskTolerance.AGGRESSIVE, InvestmentHorizon.SHORT_TERM,
            InvestmentStyle.GROWTH, BigDecimal.valueOf(100), BigDecimal.valueOf(20),
            null, null
        );
        assertEquals(0.30, aggressive.maxPositionRatio());
    }
}
