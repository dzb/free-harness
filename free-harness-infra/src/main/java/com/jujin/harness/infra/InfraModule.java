package com.jujin.harness.infra;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 基础设施模块 — web 检索 / MCP 外部工具 / 长期记忆（审计 2026-11-18 §6.1 拆分落地）。
 *
 * <p><b>为什么独立成模块</b>：这些能力与行情数据无关，却被 {@code diagnosis} 直接使用
 * （ResearchManager 的 web 核验、DiagnosisMemory 的长期记忆、orchestration 的 MCP 工具）。
 * 放在 {@code market} 里导致"诊断必须依赖行情层才能联网检索"，边界失真：{@code market}
 * 从"A 股数据层"变成了"所有非 UI 基础设施"。
 *
 * <p><b>依赖方向</b>：{@code agent ← market ← infra ← diagnosis/strategy/backtest ← app}。
 * infra 只用 market 的共享原语（{@code DataLayout} 路径真源 / {@code DataUtils} 工具 /
 * {@code HttpClientFacade} HTTP 门面），不反向依赖 market 的业务服务；market 也不再
 * 引用 infra（接线全部集中在本模块）。
 */
public final class InfraModule implements ModuleEx {



    private static final Logger LOG = LoggerFactory.getLogger(InfraModule.class);

    @Override
    public void bind(Binder b) {
        // 通知发送基础设施（2026-11-19 S3-1：market/diagnosis 只发布事件，
        // webhook 发送统一由 app 层 EventStreamModule 消费事件后调用本客户端）
        b.bind(com.jujin.harness.infra.notification.WebhookClient.class)
            .to(com.jujin.harness.infra.notification.WebhookClient.class);

        // ── IoC bindings ──────────────────────────────────────
        b.bind(com.jujin.harness.infra.memory.MemoryStore.class)
            .to(com.jujin.harness.infra.memory.MemoryStore.class);
        b.bind(com.jujin.harness.infra.document.DocumentChunkStore.class)
            .to(com.jujin.harness.infra.document.DocumentChunkStore.class);
        b.bind(com.jujin.harness.infra.web.DocumentKnowledgeIndex.class).to(c ->
            new com.jujin.harness.infra.web.DocumentKnowledgeIndex(
                c.get(Database.class), c.get(com.jujin.harness.infra.document.DocumentChunkStore.class)));
        // 搜索凭据/联网开关单一持有者（POST /api/setup/search 热更新，WebToolsService 每次调用读它）
        b.bind(com.jujin.harness.infra.web.SearchCredentials.class)
            .to(com.jujin.harness.infra.web.SearchCredentials.class);
        b.bind(com.jujin.harness.infra.web.EgressPolicy.class)
            .to(com.jujin.harness.infra.web.EgressPolicy.class);
        b.bind(com.jujin.harness.infra.web.WebToolsService.class)
            .to(com.jujin.harness.infra.web.WebToolsService.class);
        b.bind(com.jujin.harness.infra.mcp.McpToolsService.class)
            .to(com.jujin.harness.infra.mcp.McpToolsService.class);

        // ── 能力池贡献 ────────────────────────────────────────
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.infra.memory.MemoryAbility.class);
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.infra.web.WebResearchAbility.class);
        b.contribute(com.jujin.harness.agent.ability.Ability.class)
            .addDeferred(com.jujin.harness.infra.mcp.McpExternalAbility.class);

        // ── shutdown：MCP stdio 子进程必须先杀，否则 JVM 退出会挂住等子进程 ──
        b.contribute(RuntimeHook.class).add("infra.shutdown", new RuntimeHook() {
            @Override public void start(Container c) {}
            @Override public void stop(Container c) {
                try { c.get(com.jujin.harness.infra.mcp.McpToolsService.class).close(); }
                catch (Exception e) { LOG.debug("McpToolsService close: {}", e.getMessage()); }
            }
        }).afterIfPresent("data.cache.shutdown");
    }
}
