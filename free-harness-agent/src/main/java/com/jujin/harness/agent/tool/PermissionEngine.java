package com.jujin.harness.agent.tool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import java.util.function.BiPredicate;

/**
 * 工具权限引擎 — 吸收自 solon-ai `solon-ai-harness/.../permission/PermissionEngine.java`。
 *
 * <p>规则按 priority 排序（数值大者优先）；同 priority 下命中规则按
 * DENY > ASK > ALLOW 收敛（防"一条规则放行掩盖另一条拒绝"）。无规则命中时
 * 返回 defaultDecision（调用方设）。内置 DENY 最优先；内置 ASK 仅作缺省兜底（用户规则可压过）。</p>
 *
 * <p>本引擎只判定、不执行（不弹 UI、不中断循环）——调用方拿 Decision 自行处置。
 * 与 {@link com.jujin.harness.agent.tool.ToolLoopGuard} 分工：Guard 管"循环是否空转"，
 * 本引擎管"这次调用是否越权"。</p>
 */
public final class PermissionEngine {

    public enum Decision { ALLOW, DENY, ASK }

    /** 单条规则：工具名模式 + 可选参数匹配器 + priority + 行为。 */
    public record Rule(
        String name,
        /** 工具名匹配：精确或前缀通配（"web_*"）。null/空 = 匹配所有工具。 */
        String toolPattern,
        Decision behavior,
        int priority,
        /** 参数匹配器（args, category 输出）；null = 不看参数只看工具名。 */
        BiPredicate<Map<String, Object>, StringBuilder> matcher,
        /** 命中时的说明（进审批卡/日志）。 */
        String reason
    ) {
        public static Rule of(String name, String toolPattern, Decision behavior,
                              int priority, String reason) {
            return new Rule(name, toolPattern, behavior, priority, null, reason);
        }
        public static Rule of(String name, String toolPattern, Decision behavior, int priority,
                              BiPredicate<Map<String, Object>, StringBuilder> matcher, String reason) {
            return new Rule(name, toolPattern, behavior, priority, matcher, reason);
        }
    }

    public record Evaluation(Decision decision, String ruleName, String reason) {}

    /** 已按 priority DESC 排序。volatile：支持 replaceRules 热重载（同一实例换规则，注入方引用不变）。 */
    private volatile List<Rule> rules;
    private final Decision defaultDecision;

    public PermissionEngine(List<Rule> rules, Decision defaultDecision) {
        this.rules = rules.stream()
            .sorted(java.util.Comparator.comparingInt(Rule::priority).reversed())
            .toList();
        this.defaultDecision = defaultDecision;
    }

    /**
     * 热重载用户规则（同一实例内换规则——注入方持有的引用不变）。
     * 规则源（permissions.json）由宿主层负责读写；本类只管排序与判定。
     */
    public void replaceRules(List<Rule> newRules) {
        this.rules = newRules.stream()
            .sorted(java.util.Comparator.comparingInt(Rule::priority).reversed())
            .toList();
    }

    /**
     * 评估一次工具调用。
     *
     * @param args LLM tool_call 的 arguments（参数匹配器输入；可为 null）
     * @param category 契约/类别输出槽（匹配器可写入说明，如命中的黑名单细节）；可传 null
     */
    public Evaluation evaluate(String toolName, Map<String, Object> args, StringBuilder category) {
        // 内置规则优先：同 priority 下 DENY > ASK > ALLOW 收敛
        Decision builtin = Decision.ALLOW;
        String builtinReason = null;
        for (Rule r : rules) {
            if (!matches(r, toolName, args, category)) continue;
            if (r.priority() >= 100) {   // 内置段
                if (r.behavior() == Decision.DENY
                    || (builtin == Decision.ALLOW && r.behavior() == Decision.ASK)) {
                    builtin = r.behavior();
                    builtinReason = r.reason() != null ? r.reason() : r.name();
                }
            }
        }
        if (builtin == Decision.DENY)
            return new Evaluation(Decision.DENY, "内置防御规则", builtinReason);

        // 用户规则段：第一条命中即返回（priority DESC 排序保证先高后低）
        for (Rule r : rules) {
            if (r.priority() >= 100) continue;
            if (!matches(r, toolName, args, category)) continue;
            return new Evaluation(r.behavior(), r.name(), r.reason());
        }

        if (builtin == Decision.ASK)
            return new Evaluation(Decision.ASK, "内置防御规则", builtinReason);
        return new Evaluation(defaultDecision, null, null);
    }

    private boolean matches(Rule r, String toolName, Map<String, Object> args, StringBuilder category) {
        if (r.toolPattern() != null && !r.toolPattern().isBlank()) {
            String p = r.toolPattern();
            boolean hit = p.endsWith("*")
                ? toolName.startsWith(p.substring(0, p.length() - 1))
                : toolName.equals(p);
            if (!hit) return false;
        }
        if (r.matcher() != null && !r.matcher().test(args == null ? Map.of() : args, category))
            return false;
        return true;
    }
}
