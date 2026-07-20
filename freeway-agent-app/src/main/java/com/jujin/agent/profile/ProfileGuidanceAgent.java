package com.jujin.agent.profile;

import com.jujin.agent.profile.InvestorProfile.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 画像引导Agent - 通过多轮对话收集用户投资偏好
 *
 * <p>引导流程：
 * <ol>
 *   <li>风险承受能力评估
 *   <li>投资期限设定
 *   <li>投资风格推荐
 *   <li>资金规模设定
 *   <li>确认并保存
 * </ol>
 */
public final class ProfileGuidanceAgent {

    private static final Logger LOG = LoggerFactory.getLogger(ProfileGuidanceAgent.class);

    private final UserProfileStore profileStore;
    private final Map<String, ConversationSession> activeSessions;

    public ProfileGuidanceAgent(UserProfileStore profileStore) {
        this.profileStore = profileStore;
        this.activeSessions = new ConcurrentHashMap<>();
    }

    /**
     * 开始画像引导流程
     */
    public GuidanceResponse startGuidance(String userId) {
        // 检查是否已有画像
        if (profileStore.exists(userId)) {
            LOG.info("User {} already has profile, loading existing", userId);
            var profile = profileStore.load(userId).orElseThrow();
            return GuidanceResponse.existingProfile(profile);
        }

        // 创建新会话
        ConversationSession session = ConversationSession.start(userId);
        activeSessions.put(userId, session);

        LOG.info("Started guidance session {} for user {}", session.sessionId(), userId);

        // 返回第一个问题
        return generateQuestion(session, ConversationSession.Step.RISK_TOLERANCE);
    }

    /**
     * 处理用户回答
     */
    public GuidanceResponse handleAnswer(String userId, String userInput) {
        ConversationSession session = activeSessions.get(userId);
        if (session == null) {
            LOG.warn("No active session for user {}", userId);
            return GuidanceResponse.error("会话已过期，请重新开始");
        }

        ConversationSession.Step currentStep = session.getCurrentStep();

        // 解析用户输入
        ParseResult parseResult = parseAnswer(currentStep, userInput);

        if (!parseResult.success()) {
            // 需要澄清
            LOG.debug("Parse failed for step {}: {}", currentStep, parseResult.message());
            return GuidanceResponse.clarification(parseResult.message());
        }

        // 记录答案
        session.recordAnswer(currentStep, parseResult.value());
        LOG.debug("Recorded answer for step {}: {}", currentStep, parseResult.value());

        // 移动到下一步
        session.moveToNextStep();
        ConversationSession.Step nextStep = session.getCurrentStep();

        // 检查是否完成
        if (nextStep == ConversationSession.Step.CONFIRMATION) {
            // 构建画像
            InvestorProfile profile = buildProfile(session);
            return GuidanceResponse.confirmation(profile, session.getProgress());
        }

        // 返回下一个问题
        return generateQuestion(session, nextStep);
    }

    /**
     * 确认并保存画像
     */
    public GuidanceResponse confirmProfile(String userId) {
        ConversationSession session = activeSessions.get(userId);
        if (session == null) {
            return GuidanceResponse.error("会话已过期");
        }

        if (!session.isComplete()) {
            return GuidanceResponse.error("画像未完成");
        }

        // 构建并保存画像
        InvestorProfile profile = buildProfile(session);
        profileStore.save(profile);

        // 清理会话
        activeSessions.remove(userId);

        LOG.info("Profile saved and session closed for user {}", userId);
        return GuidanceResponse.complete(profile);
    }

    /**
     * 生成问题
     */
    private GuidanceResponse generateQuestion(ConversationSession session, ConversationSession.Step step) {
        return switch (step) {
            case RISK_TOLERANCE -> GuidanceResponse.question(
                step,
                "您对投资风险的态度是？",
                List.of(
                    "A. 保守型 - 追求稳定，不愿承受本金损失",
                    "B. 稳健型 - 接受适度风险，追求稳健增长",
                    "C. 进取型 - 追求高收益，能承受较大波动"
                ),
                session.getProgress()
            );
            case INVESTMENT_HORIZON -> GuidanceResponse.question(
                step,
                "您的投资期限是？",
                List.of(
                    "A. 短期（1年以内）- 快速获利",
                    "B. 中期（1-3年）- 稳健增长",
                    "C. 长期（3年以上）- 价值投资"
                ),
                session.getProgress()
            );
            case INVESTMENT_STYLE -> {
                InvestmentStyle recommended = recommendStyle(session);
                yield GuidanceResponse.question(
                    step,
                    "推荐投资风格：" + recommended.label() + "，是否接受？",
                    List.of(
                        "A. 接受推荐 - " + recommended.label(),
                        "B. 价值投资 - " + InvestmentStyle.VALUE.description(),
                        "C. 成长投资 - " + InvestmentStyle.GROWTH.description(),
                        "D. 趋势 - " + InvestmentStyle.TREND.description()
                    ),
                    session.getProgress()
                );
            }
            case CAPITAL_SIZE -> GuidanceResponse.inputRequired(
                step,
                "请输入您的投资资金规模（万元）：",
                "例如：100（表示100万元）",
                session.getProgress()
            );
            default -> throw new IllegalStateException("Unexpected step: " + step);
        };
    }

    /**
     * 解析用户输入
     */
    private ParseResult parseAnswer(ConversationSession.Step step, String userInput) {
        if (userInput == null || userInput.isBlank()) {
            return ParseResult.failure("输入不能为空");
        }

        String input = userInput.trim().toUpperCase();

        return switch (step) {
            case RISK_TOLERANCE -> parseRiskTolerance(input);
            case INVESTMENT_HORIZON -> parseHorizon(input);
            case INVESTMENT_STYLE -> parseStyle(input);
            case CAPITAL_SIZE -> parseCapital(userInput.trim());
            default -> ParseResult.failure("未知步骤");
        };
    }

    private ParseResult parseRiskTolerance(String input) {
        return switch (input) {
            case "A", "保守", "保守型" -> ParseResult.success(RiskTolerance.CONSERVATIVE);
            case "B", "稳健", "稳健型" -> ParseResult.success(RiskTolerance.BALANCED);
            case "C", "进取", "进取型" -> ParseResult.success(RiskTolerance.AGGRESSIVE);
            default -> ParseResult.failure("请输入A、B或C");
        };
    }

    private ParseResult parseHorizon(String input) {
        return switch (input) {
            case "A", "短期" -> ParseResult.success(InvestmentHorizon.SHORT_TERM);
            case "B", "中期" -> ParseResult.success(InvestmentHorizon.MEDIUM_TERM);
            case "C", "长期" -> ParseResult.success(InvestmentHorizon.LONG_TERM);
            default -> ParseResult.failure("请输入A、B或C");
        };
    }

    private ParseResult parseStyle(String input) {
        return switch (input) {
            case "A", "接受", "接受推荐" -> {
                // 使用推荐的风格（需要从会话获取）
                yield ParseResult.success(null); // 稍后从recommendStyle获取
            }
            case "B", "价值", "价值投资" -> ParseResult.success(InvestmentStyle.VALUE);
            case "C", "成长", "成长投资" -> ParseResult.success(InvestmentStyle.GROWTH);
            case "D", "趋势", "趋势投资" -> ParseResult.success(InvestmentStyle.TREND);
            default -> ParseResult.failure("请输入A、B、C或D");
        };
    }

    private ParseResult parseCapital(String input) {
        try {
            BigDecimal capital = new BigDecimal(input);
            if (capital.compareTo(BigDecimal.ZERO) <= 0) {
                return ParseResult.failure("资金金额必须大于0");
            }
            if (capital.compareTo(BigDecimal.valueOf(10000)) > 0) {
                return ParseResult.failure("资金金额不能超过10000万元");
            }
            return ParseResult.success(capital);
        } catch (NumberFormatException e) {
            return ParseResult.failure("请输入有效的数字，例如：100");
        }
    }

    /**
     * 智能推荐投资风格
     */
    private InvestmentStyle recommendStyle(ConversationSession session) {
        RiskTolerance risk = session.getAnswer(ConversationSession.Step.RISK_TOLERANCE);

        // 风险承受度递增 → 风格递进：价值 < 成长(GARP) < 趋势(动量)
        return switch (risk) {
            case CONSERVATIVE -> InvestmentStyle.VALUE;   // 保守 → 价值逆向
            case BALANCED -> InvestmentStyle.GROWTH;      // 稳健 → 成长GARP
            case AGGRESSIVE -> InvestmentStyle.TREND;     // 进取 → 趋势动量
        };
    }

    /**
     * 从会话构建画像
     */
    private InvestorProfile buildProfile(ConversationSession session) {
        RiskTolerance risk = session.getAnswer(ConversationSession.Step.RISK_TOLERANCE);
        InvestmentHorizon horizon = session.getAnswer(ConversationSession.Step.INVESTMENT_HORIZON);
        InvestmentStyle style = session.getAnswer(ConversationSession.Step.INVESTMENT_STYLE);
        BigDecimal capital = session.getAnswer(ConversationSession.Step.CAPITAL_SIZE);

        // 如果用户选择"接受推荐"，使用推荐的风格
        if (style == null) {
            style = recommendStyle(session);
        }

        // 计算单笔最大投资（总资金的20%）
        BigDecimal maxSinglePosition = capital.multiply(BigDecimal.valueOf(0.2));

        LocalDateTime now = LocalDateTime.now();
        return new InvestorProfile(
            session.userId(),
            risk,
            horizon,
            style,
            capital,
            maxSinglePosition,
            now,
            now
        );
    }

    /**
     * 解析结果
     */
    private record ParseResult(boolean success, Object value, String message) {
        static ParseResult success(Object value) {
            return new ParseResult(true, value, null);
        }

        static ParseResult failure(String message) {
            return new ParseResult(false, null, message);
        }
    }

    /**
     * 引导响应
     */
    public sealed interface GuidanceResponse {

        /**
         * 提问（选择题）
         */
        record Question(
            ConversationSession.Step step,
            String question,
            List<String> options,
            int progress
        ) implements GuidanceResponse {}

        /**
         * 需要输入（文本框）
         */
        record InputRequired(
            ConversationSession.Step step,
            String question,
            String placeholder,
            int progress
        ) implements GuidanceResponse {}

        /**
         * 需要澄清
         */
        record Clarification(String message) implements GuidanceResponse {}

        /**
         * 确认画像
         */
        record Confirmation(InvestorProfile profile, int progress) implements GuidanceResponse {}

        /**
         * 完成
         */
        record Complete(InvestorProfile profile) implements GuidanceResponse {}

        /**
         * 已有画像
         */
        record ExistingProfile(InvestorProfile profile) implements GuidanceResponse {}

        /**
         * 错误
         */
        record Error(String message) implements GuidanceResponse {}

        // 工厂方法
        static Question question(ConversationSession.Step step, String question, List<String> options, int progress) {
            return new Question(step, question, options, progress);
        }

        static InputRequired inputRequired(ConversationSession.Step step, String question, String placeholder, int progress) {
            return new InputRequired(step, question, placeholder, progress);
        }

        static Clarification clarification(String message) {
            return new Clarification(message);
        }

        static Confirmation confirmation(InvestorProfile profile, int progress) {
            return new Confirmation(profile, progress);
        }

        static Complete complete(InvestorProfile profile) {
            return new Complete(profile);
        }

        static ExistingProfile existingProfile(InvestorProfile profile) {
            return new ExistingProfile(profile);
        }

        static Error error(String message) {
            return new Error(message);
        }
    }
}
