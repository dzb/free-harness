package com.jujin.harness.agent.ability;

import com.jujin.harness.agent.tool.ToolDef;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 领域能力 — agent 应用概念模型的第一等公民。
 *
 * <p>概念表（来自用户对 agent 应用的分析，与 cindy 插件 / solon-ai Talent 对应）：
 * <pre>
 *   Harness  决定 agent 怎么跑（循环/会话/审批/推送/实验），并持有能力池   ×1
 *   Ability  一个领域的完整本事，有边界、有"何时用"                      ×N
 *   Tool     能力对模型露出的一个具体动作                                 ×M
 *   Agent    从能力池里选出的组合 —— 不是容器，是选择结果                 M:N
 * </pre>
 *
 * <p>Ability 是"本事的边界"而不只是工具束：除 {@link #tools()} 外还声明
 * {@link #whenToUse()}（给 LLM/prompt 的"何时用"一句话）。工具可以随运行绑定
 * 变化（如 MarketDataAbility 的 refresh_data 需要当次诊断的 DataFetchSnapshot），所以
 * {@link #tools(Bindings)} 收运行绑定而不是无参。
 *
 * <p>实现类经 {@code b.contribute(Ability.class).add(Xxx.class)} 注册进
 * {@link AbilityRegistry}（能力池）；Agent 经 {@link AgentSpec} 从池里选择。
 */
public interface Ability {

    /** 能力唯一标识（AgentSpec 引用它做选择），如 {@code web-research}。 */
    String id();

    /** 人类可读名称（观测接口/日志用）。 */
    String title();

    /** 何时用 — 一句话边界声明，进 prompt 与 /api/tools 观测。 */
    String whenToUse();

    /**
     * 本次运行下该能力对模型露出的工具面。
     *
     * @param run 运行绑定（code/market/session 等）；无运行态的能力忽略它
     * @return 工具定义列表；可为空（纯指令能力）
     */
    java.util.List<ToolDef> tools(Bindings run);

    /**
     * 审批策略 — cindy approval-policy 的"单一真源"：一个工具是否免审由
     * 声明它的 Ability 决定，不散落在分发代码里。
     *
     * <p>缺省（只读自动放行）：readOnly 工具免审，其余一律待审批（fail-closed）。
     * 有写副作用且愿意默认放行的能力（如 MCP 外部工具经 {@code MCP_APPROVAL=allow}）
     * 覆写此方法。
     *
     * @param toolName 工具名
     * @param readOnly 工具的只读标记
     */
    default boolean autoAllow(String toolName, boolean readOnly) {
        return readOnly;
    }

    /**
     * Explicit owner opt-in for HEAVY tools (2026-12-24 approval minimization).
     * Built-in owners declare bounded read-only analysis and user-initiated,
     * idempotent jobs here; MCP declares its MCP_APPROVAL=allow configuration here.
     * This is not the generic autoAllow: AUTO mode, remembered approvals and
     * default owner policies still cannot bypass the HEAVY gate.
     */
    default boolean autoAllowHeavy(String toolName, boolean readOnly) {
        return false;
    }

    /**
     * 运行绑定 — 一次 agent 运行的上下文值（股票代码、市场、DataFetchSnapshot 等）。
     * 不可变；{@link #NONE} 为无绑定缺省。
     */
    final class Bindings {

        public static final Bindings NONE = new Bindings(Map.of());

        private final Map<String, Object> values;

        private Bindings(Map<String, Object> values) { this.values = Map.copyOf(values); }

        /**
         * null 值容忍 — 运行绑定的项常有条件缺席（如同步诊断路径无 SSE 监听），
         * 过滤 null 项而不是让调用方处处判空（Map.copyOf 拒 null 值）。
         */
        public static Bindings of(Map<String, Object> values) {
            if (values == null || values.isEmpty()) return NONE;
            var cleaned = new LinkedHashMap<String, Object>();
            for (var e : values.entrySet())
                if (e.getValue() != null) cleaned.put(e.getKey(), e.getValue());
            return cleaned.isEmpty() ? NONE : new Bindings(cleaned);
        }

        public static Bindings of(String k1, Object v1) {
            return of(Map.of(k1, v1));
        }

        public Object get(String key) { return values.get(key); }

        public <T> T get(String key, Class<T> type) {
            Object v = values.get(key);
            return type.isInstance(v) ? type.cast(v) : null;
        }

        public boolean has(String key) { return values.containsKey(key); }

        public boolean isEmpty() { return values.isEmpty(); }
    }
}
