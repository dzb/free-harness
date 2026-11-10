package com.jujin.harness.agent.ability;



/**
 * 分析型能力 — 与 {@link Ability}（工具型）并列的第二个 SPI 变体。
 *
 * <p>工具型能力回答"模型能调用什么动作"；分析型能力回答"**模型能向谁定向追问**"。
 * 首批实例 = 诊股的 7 个角色分析师：每个声明自己的"何时深挖"边界
 * （{@link #whenToUse()}），并支持带着具体问题被重新唤起
 * （{@link #analyze(String, String, Bindings)}）——这是固定 DAG 做不到的定向追问。
 *
 * <p>与 Tool 的关系：分析能力不直接进 LLM 工具面；编排 agent 经
 * {@code ask_analyst} 门面工具（其内部调用本 SPI）消费它们。
 */
public interface AnalysisAbility {

    /** 能力唯一标识，如 {@code analyst-fundamentals}。 */
    String id();

    /** 人类可读名称，如"基本面分析"。 */
    String title();

    /** 何时深挖此维度 — 给编排 agent 的边界声明。 */
    String whenToUse();

    /**
     * 定向追问 — 带着具体问题重新唤起该领域分析。
     *
     * @param question    追问（应有指向：验证某个假设/消除某处矛盾/量化某个影响）
     * @param priorReport 该分析师的原报告（可空——首次冷启动追问）
     * @param run         运行绑定（styleCtx 风格上下文等）
     * @return 追问回答文本（直接进编排 agent 上下文）
     */
    String analyze(String question, String priorReport, Ability.Bindings run) throws Exception;
}
