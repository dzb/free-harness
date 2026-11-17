package com.jujin.harness.diagnosis.prompt;

import com.jujin.harness.diagnosis.AnalystRegistry;

import java.util.List;

/**
 * 诊断角色目录 — 角色身份/职责/权限的单源（轮次 7 治理：此前英文身份写死在
 * 各 prompt 文本、职责一句话只在 AGENTS.md、权限边界只存在于"没给工具"的
 * 事实里）。
 *
 * <p>与既有双单源的分工（轮次 2 纪律：不建重复源）：
 * <ul>
 *   <li>中文显示名 → {@link AnalystRegistry}（分析师）+
 *       {@code DiagnosisInterceptor.NODE_LABELS}（节点动作名，如"研报综合"）
 *       ——SSE 展示层继续从它们取；</li>
 *   <li>本目录补的是此前无单源的两列：<b>prompt 英文身份</b>（供 prompt 常量
 *       拼接与 AgentView 展示）与<b>职责/权限</b>（角色边界治理的可观测面）。</li>
 * </ul>
 *
 * <p>{@code id} 是 SSE/FlowContext 事实 id（{@code role_market}、{@code manager}、
 * {@code pm}…）——与 NODE_LABELS 的 key 全等（由 RoleCatalogTest 钉住）。
 * {@code core:*} 是 FlowEngine TaskHandler 绑定键，另一维度。
 *
 * <p>权限四级：{@link Right#ANALYST} 只读取证+接收质询 / {@link Right#INQUIRY_SYNTHESIS}
 * 质询权+综合职责、无决策权 / {@link Right#PURE_REASONING} 纯推理（无工具）/
 * {@link Right#DECISION} 唯一决策权、无工具。
 */
public final class RoleCatalog {

    private RoleCatalog() {}

    public enum Right {
        ANALYST("只读取证 + 接收质询"),
        INQUIRY_SYNTHESIS("质询权 + 综合职责，无决策权"),
        PURE_REASONING("纯推理（无工具）"),
        DECISION("唯一决策权（无工具）");

        private final String text;
        Right(String text) { this.text = text; }
        public String text() { return text; }
    }

    /** @param id SSE/FlowContext 事实 id（与 NODE_LABELS key 全等） */
    public record Role(String id, String identity, String displayName, String duty, Right right) {}

    // ── prompt 拼接用身份常量（前缀稳定性：常量不变则 prompt 字节不变）──
    public static final String IDENTITY_MANAGER = "CHIEF RESEARCH DIRECTOR";
    public static final String IDENTITY_PM = "Portfolio Manager";

    private static Role analyst(String id, String identity, String displayName, String duty) {
        return new Role(id, identity, displayName, duty, Right.ANALYST);
    }

    private static Role core(String id, String identity, String displayName, String duty, Right right) {
        return new Role(id, identity, displayName, duty, right);
    }

    /** 14 角色全集——分析师 7 + 核心节点 7。增删角色 = 改本表 + 跑 RoleCatalogTest。 */
    public static final List<Role> ALL = List.of(
        analyst(AnalystRegistry.ALL.get(0).role(), "Technical Analyst",
            "技术面分析师", "量价/趋势/多周期一致性技术证据"),
        analyst(AnalystRegistry.ALL.get(1).role(), "Fundamental Analyst",
            "基本面分析师", "财务/估值/盈利质量证据"),
        analyst(AnalystRegistry.ALL.get(2).role(), "Sentiment Analyst",
            "情绪分析师", "情绪与事实背离、极端情绪判定"),
        analyst(AnalystRegistry.ALL.get(3).role(), "News Analyst",
            "新闻分析师", "事件核验、price-in 程度判定"),
        analyst(AnalystRegistry.ALL.get(4).role(), "Policy Analyst",
            "政策分析师", "政策传导链与反向风险"),
        analyst(AnalystRegistry.ALL.get(5).role(), "Lockup Analyst",
            "解禁分析师", "解禁/减持/可交换债供给面"),
        analyst(AnalystRegistry.ALL.get(6).role(), "Hot Money Analyst",
            "游资分析师", "主力资金/席位行为/炒作阶段"),
        core("manager", IDENTITY_MANAGER, "研究总监",
            "综合 7 报告立论点、裁决矛盾（ask_analyst ≤3）", Right.INQUIRY_SYNTHESIS),
        core("assumptions", "Assumption Extractor", "假设评估",
            "提取可证伪假设与失效阈值", Right.PURE_REASONING),
        core("observer", "Bias Hunter", "观察员",
            "独立挑思维盲区与证伪视角", Right.PURE_REASONING),
        core("catalyst", "Catalyst Hunter", "催化事件探测",
            "未来 1-6 月催化事件与时间窗", Right.PURE_REASONING),
        core("plan", "Planning Specialist", "投资计划",
            "入场/加仓/止损/目标价位", Right.PURE_REASONING),
        core("trader", "Trading Specialist", "交易方案",
            "仓位节奏/分批/风控执行", Right.PURE_REASONING),
        core("pm", IDENTITY_PM, "投资决策负责人",
            "唯一决策者：五档裁决 + 置信度 + 失效条件", Right.DECISION));

    /** 按 id 查（SSE node / ctx 键）；未注册返回 null。 */
    public static Role byId(String id) {
        return ALL.stream().filter(r -> r.id().equals(id)).findFirst().orElse(null);
    }
}
