package com.jujin.agent.profile;

import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;

/**
 * 画像引导会话 - 管理多轮对话状态
 *
 * <p>追踪用户在画像构建流程中的进度和答案。
 */
public class ConversationSession {

    private final String sessionId;
    private final String userId;
    private Step currentStep;
    private final Map<Step, Object> answers;
    private final LocalDateTime startedAt;

    private ConversationSession(String userId, Step initialStep) {
        this.sessionId = UUID.randomUUID().toString().substring(0, 8);
        this.userId = userId;
        this.currentStep = initialStep;
        this.answers = new EnumMap<>(Step.class);
        this.startedAt = LocalDateTime.now();
    }

    /**
     * 引导步骤
     */
    public enum Step {
        RISK_TOLERANCE(1, "风险承受能力"),
        INVESTMENT_HORIZON(2, "投资期限"),
        INVESTMENT_STYLE(3, "投资风格"),
        CAPITAL_SIZE(4, "资金规模"),
        CONFIRMATION(5, "确认");

        private final int order;
        private final String label;

        Step(int order, String label) {
            this.order = order;
            this.label = label;
        }

        public int order() { return order; }
        public String label() { return label; }

        public Step next() {
            return switch (this) {
                case RISK_TOLERANCE -> INVESTMENT_HORIZON;
                case INVESTMENT_HORIZON -> INVESTMENT_STYLE;
                case INVESTMENT_STYLE -> CAPITAL_SIZE;
                case CAPITAL_SIZE -> CONFIRMATION;
                case CONFIRMATION -> null;
            };
        }
    }

    /**
     * 创建新会话
     */
    public static ConversationSession start(String userId) {
        return new ConversationSession(userId, Step.RISK_TOLERANCE);
    }

    /**
     * 记录答案
     */
    public void recordAnswer(Step step, Object answer) {
        if (step != currentStep) {
            throw new IllegalStateException("Cannot record answer for step " + step + " when current step is " + currentStep);
        }
        answers.put(step, answer);
    }

    /**
     * 移动到下一步
     */
    public void moveToNextStep() {
        Step next = currentStep.next();
        if (next == null) {
            throw new IllegalStateException("Already at final step");
        }
        currentStep = next;
    }

    /**
     * 获取答案
     */
    @SuppressWarnings("unchecked")
    public <T> T getAnswer(Step step) {
        return (T) answers.get(step);
    }

    /**
     * 检查是否完成
     */
    public boolean isComplete() {
        return currentStep == Step.CONFIRMATION && answers.containsKey(Step.CAPITAL_SIZE);
    }

    /**
     * 获取进度百分比
     */
    public int getProgress() {
        return (int) ((currentStep.order() / 5.0) * 100);
    }

    // Getters
    public String sessionId() { return sessionId; }
    public String userId() { return userId; }
    public Step getCurrentStep() { return currentStep; }
    public LocalDateTime startedAt() { return startedAt; }
    public boolean hasAnswer(Step step) { return answers.containsKey(step); }
}
