package com.jujin.harness.diagnosis.runner;

import com.jujin.harness.agent.ability.AbilityRegistry;
import com.jujin.harness.agent.runner.AgentRunner;
import com.jujin.harness.agent.runner.ReviewGate;
import com.jujin.harness.agent.runner.ReviewPolicy;
import com.jujin.harness.agent.tool.ToolRuntime;
import com.jujin.harness.diagnosis.LlmClient;

/**
 * 自由循环装配单源（轮次 2 复审补收：AgentRunner 的 4 个消费方
 * ——PmLoopDiagnosis / ResearchManager ×2 / AgentHeartbeat——此前各自
 * 逐字装配 {@code new AgentRunner(new LlmTurnChat(llm), toolRuntime,
 * abilities, new ReviewGate(policy), budget)}，observer 包装 lambda
 * 三处逐字。LLM 档位 / 预算 / 复核策略是各消费方的**特化参数**（不重复），
 * 装配骨架是**同一职责**（收口于此——改动如 LlmTurnChat 增参、observer
 * 包装加节流，一处改）。
 *
 * <p>"AgentLoop vs PM Loop"判定（2026-11-17 审计问询）：不算重复——
 * PM Loop 是 AgentRunner 的消费方/特化（SPEC + preamble + outputSpec +
 * parseResult），工具循环实现零重复；本工厂收的是**消费方侧的装配样板**。
 */
public final class AgentRunnerFactory {

    private AgentRunnerFactory() {}

    /** 标准装配：LlmTurnChat 适配 + ReviewGate 包装 + 预算。 */
    public static AgentRunner runner(LlmClient llm, ToolRuntime toolRuntime,
                                     AbilityRegistry abilities, ReviewPolicy reviewPolicy,
                                     AgentRunner.RunBudget budget) {
        return new AgentRunner(new LlmTurnChat(llm), toolRuntime, abilities,
            new ReviewGate(reviewPolicy), budget);
    }

    /** 无复核装配（短预算单行动场景：心跳/复核开销不值得——P2-4 判定）。 */
    public static AgentRunner runnerNoReview(LlmClient llm, ToolRuntime toolRuntime,
                                             AbilityRegistry abilities,
                                             AgentRunner.RunBudget budget) {
        return new AgentRunner(new LlmTurnChat(llm), toolRuntime, abilities,
            new ReviewGate((v, ev, sp) -> ReviewPolicy.Review.fp()), budget);
    }

    /**
     * SSE 工具轨迹观察者包装（观察者异常不得打断工具循环——三消费方逐字样板）。
     */
    public static java.util.function.Consumer<com.jujin.harness.agent.runner.AgentRunner.ToolUse>
            safeObserver(java.util.function.Consumer<com.jujin.harness.agent.runner.AgentRunner.ToolUse> observer) {
        return observer == null ? null : use -> {
            try { observer.accept(use); } catch (Exception ignored) { }
        };
    }
}
