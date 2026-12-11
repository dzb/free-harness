package com.jujin.harness.app.chat.subagent;

import com.jujin.harness.agent.ability.AgentSpec;
import java.util.List;
import java.util.Set;

/**
 * 只读子代理画像：独立 system/历史/工具循环，用完即走。
 *
 * <p>工具面只选只读能力组（不含 {@code subagent} 自身，禁止递归委派），并在
 * {@code deniedTools} 里再剔除写工具；运行时还有 {@code ApprovalScope(READONLY)}
 * 作第二道硬保险。不传父会话历史，也不写父历史。
 */
public final class SubagentProfile {

    public static final List<String> ABILITY_IDS = List.of(
        "quotes",
        "market-data",
        "fundamentals",
        "web-research",
        "diagnosis-history",
        "research-reports",
        "macro",
        "moneyflow",
        "data-router");

    /** 写工具：即使所属能力被选中也不给子代理（READONLY 模式下也会被拒）。 */
    public static final Set<String> DENIED_TOOLS = Set.of(
        "backfill_data",
        "ensure_data",
        "rebuild_periods",
        "sync_events",
        "audit_events",
        "refresh_data",
        "audit_price_factors",
        "reflect_diagnosis");

    public static final AgentSpec SPEC = new AgentSpec(
        "subagent",
        "只读研究子代理",
        ABILITY_IDS,
        DENIED_TOOLS,
        "只读研究：查询与分析数据，不写数据、不改会话、不再委派",
        "给出有证据的结论；缺什么就明确说明");

    /** 子代理 system 前缀（与父对话隔离，复用 RoleSpec 纪律：前缀稳定）。 */
    public static final String PREAMBLE = """
        你是一个只读研究子代理，由父对话临时委托完成一段独立研究。
        规则：
        - 只做查询与分析；写操作（回填/重建/同步/刷新/记忆写入等）会被权限层直接拒绝，不要尝试。
        - 结论必须基于工具返回的证据；不确定时明确写出缺什么、可以怎么补。
        - 用中文简洁作答；不要向用户反问，也不要把任务再委托给其它代理。
        - 完成后直接给出结论，不需要寒暄。
        """;

    private SubagentProfile() {}
}
