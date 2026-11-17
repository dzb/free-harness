package com.jujin.harness.diagnosis.runner;

import com.jujin.harness.agent.ability.AgentSpec;
import com.jujin.harness.agent.runner.ReviewPolicy;
import com.jujin.harness.agent.tool.ToolLoopGuard;
import com.jujin.harness.diagnosis.LlmClient;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * LLM 复核策略 — SUSPECTED 判定的结构化裁定（agent-autonomy-design §1.2）。
 *
 * <p>把守卫证据（最近调用旧→新）+ successCriteria 喂 fast model，
 * 要求输出 {@code {judgment, action, give_up}}。任何解析/通信失败
 * <b>fail-open 判误报</b>（降级为 LenientReviewPolicy 行为——复核层永不
 * 比无复核层更激进）。
 */
public final class LlmReviewPolicy implements ReviewPolicy {

    private static final Logger LOG = LoggerFactory.getLogger(LlmReviewPolicy.class);
    /** 送入 prompt 的证据条数上限（最近的优先）。 */
    static final int MAX_EVIDENCE = 8;
    /** 单条证据 input 截断长度。 */
    static final int EVIDENCE_INPUT_TRUNC = 150;

    private final LlmClient fast;

    @Inject
    public LlmReviewPolicy(@Inject("fast") LlmClient fast) {
        this.fast = fast;
    }

    @Override
    public Review review(ToolLoopGuard.Verdict verdict, List<ToolLoopGuard.Call> evidence,
                         AgentSpec spec) {
        try {
            var sb = new StringBuilder();
            sb.append("## 守卫判定\n").append(verdict.reason()).append("\n\n");
            sb.append("## 最近工具调用（旧→新）\n");
            int from = Math.max(0, evidence.size() - MAX_EVIDENCE);
            for (var c : evidence.subList(from, evidence.size())) {
                String input = c.input();
                if (input != null && input.length() > EVIDENCE_INPUT_TRUNC)
                    input = input.substring(0, EVIDENCE_INPUT_TRUNC) + "…";
                sb.append("- ").append(c.tool()).append(": ").append(input).append('\n');
            }
            if (spec != null && spec.successCriteria() != null)
                sb.append("\n## 任务成功标准（对照是否真无进展）\n")
                  .append(spec.successCriteria()).append('\n');
            sb.append("\n判定这是否为真实的死循环（而非合法的重复数据核查）。");
            sb.append("回复 JSON: {\"judgment\":\"false_positive|loop_confirmed\",");
            sb.append("\"action\":\"<loop_confirmed 时给模型的纠正指令，中文>\",");
            sb.append("\"give_up\":false}\n");

            var r = fast.chatStructured(
                com.jujin.harness.diagnosis.prompt.RoleSpec.openingZh("agent 循环守卫的复核员") + "依据调用证据与任务标准，裁定疑似死循环是误报还是实锤。"
                    + "只有当证据显示模型在无新信息产出的情况下重复相同尝试时才判 loop_confirmed。",
                sb.toString());
            // fail-open：只有显式 loop_confirmed 才判实锤；null/未知形状一律误报
            // （复核层永不比无复核层更激进——降级即 Lenient 行为）
            String judgment = r != null ? r.getString("judgment") : null;
            if (!"loop_confirmed".equalsIgnoreCase(judgment)) return Review.fp();
            String action = r.getString("action") != null && !r.getString("action").isBlank()
                ? r.getString("action") : "停止重复相同调用，改换方法或直接给出结论";
            return Boolean.TRUE.equals(r.get("give_up"))
                ? Review.giveUp(action) : Review.confirm(action);
        } catch (Exception e) {
            LOG.info("Review LLM failed (fail-open to false positive): {}", e.getMessage());
            return Review.fp();
        }
    }
}
