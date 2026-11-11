package com.jujin.harness.agent.runner;

import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.tool.ToolLoopGuard;
import java.util.List;

/**
 * 宽松缺省复核策略 — 一律判误报，行为与"无复核层"完全一致。
 *
 * <p>用途：复核层接线初期（消费循环尚未迁移到 AgentRunner 前）的行为保持缺省，
 * 以及 LLM 裁定不可用时的降级。真裁定见 diagnosis 模块的 LlmReviewPolicy。
 */
public final class LenientReviewPolicy implements ReviewPolicy {

    @Override
    public Review review(ToolLoopGuard.Verdict verdict, List<ToolLoopGuard.Call> evidence,
                         AgentSpec spec) {
        return Review.fp();
    }
}
