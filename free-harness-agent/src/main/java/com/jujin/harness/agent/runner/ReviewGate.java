package com.jujin.harness.agent.runner;

import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.tool.ToolLoopGuard;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 复核裁定闸 — ReviewPolicy 之上的执行规则（防复核自身死循环）。
 *
 * <p>规则（agent-autonomy-design §1.3）：
 * <ul>
 *   <li>误报 → 豁免继续；<b>同一工具累计 {@link #FALSE_POSITIVE_LIMIT} 次误报后
 *       不再复核该工具</b>（视为正常，策略不再被咨询）</li>
 *   <li>确认 → 纠正指令注入上下文，继续；<b>同一工具连续 {@link #CONFIRM_GIVE_UP_LIMIT}
 *       次被确认</b> → 放弃当前子目标</li>
 *   <li>策略 giveUpSubgoal 标记 → 立即放弃，优先于纠正</li>
 * </ul>
 * 实例按 run 持有（AgentRunner 每任务新建 / reset），线程安全性与 ToolLoopGuard 一致
 * （单线程循环内使用）。
 */
public final class ReviewGate {

    /** 同一工具误报累计到此即停复核（防误报反复烧 LLM）。 */
    public static final int FALSE_POSITIVE_LIMIT = 3;
    /** 同一工具连续确认到此放弃子目标。 */
    public static final int CONFIRM_GIVE_UP_LIMIT = 2;

    public enum Outcome { PROCEED, CORRECT, GIVE_UP_SUBGOAL }

    /**
     * 裁定结果。
     *
     * @param instruction 注入上下文的指令（PROCEED 时为 null；CORRECT/GIVE_UP 时为
     *                    策略给出的纠正文本或放弃说明）
     */
    public record Ruling(Outcome outcome, String instruction) {
        public static final Ruling PROCEED = new Ruling(Outcome.PROCEED, null);
    }

    private final ReviewPolicy policy;
    /** 同一工具误报累计（达到上限后该工具不再复核）。 */
    private final Map<String, Integer> falsePositives = new HashMap<>();
    /** 同一工具连续确认计数（换工具或误报即清零）。 */
    private final Map<String, Integer> confirmStreaks = new HashMap<>();

    public ReviewGate(ReviewPolicy policy) {
        this.policy = policy;
    }

    /**
     * 判定一次守卫 verdict。OK 直接放行；HARD 不应到达（ToolRuntime 已中止），
     * 防御性按放弃处理。
     */
    public Ruling judge(ToolLoopGuard.Verdict verdict, List<ToolLoopGuard.Call> evidence,
                        AgentSpec spec) {
        switch (verdict.kind()) {
            case OK -> {
                confirmStreaks.clear();
                return Ruling.PROCEED;
            }
            case HARD -> {
                return new Ruling(Outcome.GIVE_UP_SUBGOAL,
                    "守卫 HARD 判定：" + verdict.reason() + " — 放弃当前子目标");
            }
            case SUSPECTED -> { /* 走复核 */ }
        }
        String tool = verdict.tool();
        if (falsePositives.getOrDefault(tool, 0) >= FALSE_POSITIVE_LIMIT) {
            return Ruling.PROCEED;   // 该工具已证实误报常态，不再烧复核
        }

        var review = policy.review(verdict, evidence, spec);
        if (review.falsePositive()) {
            falsePositives.merge(tool, 1, Integer::sum);
            confirmStreaks.remove(tool);
            return Ruling.PROCEED;   // 累计达 FALSE_POSITIVE_LIMIT 后入口短路，策略不再被咨询
        }
        if (review.giveUpSubgoal()) {
            return new Ruling(Outcome.GIVE_UP_SUBGOAL, review.correctiveAction());
        }
        // "连续"语义：中间被其他工具的确认/误报打断即清零——只保留当前工具的 streak
        confirmStreaks.keySet().removeIf(t -> !t.equals(tool));
        int streak = confirmStreaks.merge(tool, 1, Integer::sum);
        if (streak >= CONFIRM_GIVE_UP_LIMIT) {
            return new Ruling(Outcome.GIVE_UP_SUBGOAL, review.correctiveAction());
        }
        return new Ruling(Outcome.CORRECT, review.correctiveAction());
    }

    /** 新任务/新 turn 重置（对齐 ToolLoopGuard.reset 语义）。 */
    public void reset() {
        falsePositives.clear();
        confirmStreaks.clear();
    }
}
