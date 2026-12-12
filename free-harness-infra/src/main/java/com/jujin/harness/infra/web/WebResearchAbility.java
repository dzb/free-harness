package com.jujin.harness.infra.web;

import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import java.util.List;

/**
 * Web 研究能力 — 把 {@link WebToolsService} 的 ghost 工具对（web_search/web_fetch）
 * 以 Ability 名义注册进能力池。本类只是能力元数据 + 工具面的载体；搜索链、跑题守卫、
 * SSRF 防御都在 WebToolsService 内。
 */
public final class WebResearchAbility implements Ability {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(WebResearchAbility.class);

    private final WebToolsService web;
    private final DocumentKnowledgeIndex documents;

    @com.jujin.freeway.ioc.annotation.Inject
    public WebResearchAbility(WebToolsService web, DocumentKnowledgeIndex documents) {
        this.web = web;
        this.documents = documents;
    }

    @Override public String id() { return "web-research"; }

    @Override public String title() { return "Web 研究"; }

    @Override public String whenToUse() {
        return "核验财经信息的可核验性：政策原文（site:csrc.gov.cn）、公司公告、行业数据、"
            + "时效过滤（after:日期）；以及对单个 URL 抓取正文阅读原文。"
            + "抓过的页面全文沉淀在知识层可检索（search_documents）。"
            + "分析师报告引用了无来源的数字、或需要官方口径时用它验证。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        if (web == null) return List.of();
        var out = new java.util.ArrayList<ToolDef>();
        // 关闭联网时工具仍列出：execute 会直接回「已关闭」，见 WebToolsService#tools
        out.addAll(web.tools().stream()
            .map(t -> {
                // LlmTool.parameters 是手写 Map schema → fromLegacy 桥接
                // （2026-11-07 修复：此前丢 schema 导致模型不知 url 参数）
                var b = ToolDef.builder(t.name()).network().description(t.description()).readOnly();
                b.fromLegacy(t.description(), t.parameters(), args -> web.execute(t.name(), args));
                return b.build();
            })
            .toList());
        // 片段级知识层 — 抓取网页 + 上传文档的 RAG 检索（来源/片段引用）
        if (documents != null && documents.chunks() != null) {
            String owner = run.get("userId", String.class);
            out.add(ToolDef.builder("search_documents")
                .description("检索知识库片段：本系统此前用 web_fetch 抓取过的网页，以及用户上传的"
                    + "文档（PDF/Word/文本）。按片段返回来源、标题和上下文，引用时标明来源；"
                    + "先查这里能省一次联网——『之前抓的那个页面/文件』类问题必用。")
                .param("query", "关键词（全文/片段匹配）")
                .readOnly().timeoutMs(5_000)
                .executor(args -> {
                    String q = args != null ? args.getString("query") : null;
                    if (q == null || q.isBlank()) return "query 参数缺失";
                    var hits = documents.chunks().search(q, 8, owner);
                    if (hits.isEmpty()) return "知识库无命中（只检索已索引的网页/上传文档）";
                    var sb = new StringBuilder("知识库命中（按片段）：\n");
                    for (var h : hits) {
                        String kind = "attachment".equals(h.source()) ? "附件"
                            : "web".equals(h.source()) ? "网页" : "笔记";
                        sb.append("- [").append(kind).append("] ")
                          .append(h.title() == null || h.title().isBlank() ? "(无标题)" : h.title())
                          .append(" · 片段 ").append(h.chunkIndex() + 1)
                          .append('/').append(h.chunks());
                        if (h.url() != null && !h.url().isBlank()) {
                            sb.append(" · ").append(h.url());
                        }
                        if (h.ageDays() > 30) sb.append(" · ⏳旧 ").append(h.ageDays()).append(" 天");
                        sb.append("\n  ").append(h.snippet()).append("\n");
                    }
                    return sb.toString();
                })
                .build());
        }
        return List.copyOf(out);
    }
}
