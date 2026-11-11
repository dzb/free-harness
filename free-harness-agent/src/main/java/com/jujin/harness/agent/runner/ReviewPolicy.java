package com.jujin.harness.agent.runner;

import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.tool.ToolLoopGuard;
import java.util.List;

/**
 * 复核策略 SPI — ToolLoopGuard 判定 SUSPECTED 时的消费者（cindy cortex 复核层）。
 *
 * <p>判定与消费分离：{@link com.jujin.harness.agent.tool.ToolRuntime} 只产出
 * {@link ToolLoopGuard.Verdict}（纯判定器），本 SPI 决定"疑似循环"是误报还是实锤、
 * 该给模型什么纠正指令。实现在消费侧：LLM 裁定实现驻 diagnosis 模块（LlmClient 所在地），
 * 测试与降级场景用 {@link LenientReviewPolicy}。
 */
public interface ReviewPolicy {

    /**
     * 裁定一次疑似循环。
     *
     * @param verdict  守卫判定（SUSPECTED；HARD 不进复核——ToolRuntime 已直接中止）
     * @param evidence 最近调用旧→新（{@link ToolLoopGuard#evidence()}）
     * @param spec     当前 agent 选择（含 successCriteria，供对照"是否真无进展"）
     */
    Review review(ToolLoopGuard.Verdict verdict, List<ToolLoopGuard.Call> evidence, AgentSpec spec);

    /**
     * 复核裁定。
     *
     * @param falsePositive   误报 → 豁免继续（同一工具累计 3 次误报后不再复核该工具）
     * @param correctiveAction 确认循环时注入上下文的纠正指令
     * @param giveUpSubgoal   直接放弃当前子目标（立即生效，优先于纠正）
     */
    record Review(boolean falsePositive, String correctiveAction, boolean giveUpSubgoal) {

        public static Review fp() {
            return new Review(true, null, false);
        }

        public static Review confirm(String correctiveAction) {
            return new Review(false, correctiveAction, false);
        }

        public static Review giveUp(String correctiveAction) {
            return new Review(false, correctiveAction, true);
        }
    }
}
