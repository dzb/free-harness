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

    /**
     * 联网开关是用户显式意图的幂等设置（"关闭联网"/"打开联网"），无数据副作用 →
     * 免审批直接执行；否则关掉之后再也打不开（工具本身也要过审批）。
     */
    @Override public boolean autoAllow(String toolName, boolean readOnly) {
        return readOnly || "set_web_tools".equals(toolName);
    }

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
        // 联网开关本身永远可见：否则关了联网就再也打不开（用户说"打开联网"时必须有工具可用）
        out.add(ToolDef.builder("set_web_tools")
            .description("打开/关闭联网搜索（web_search / web_fetch）。"
                + "用户说「关闭联网/别联网/不要上网」时传 enabled=false；"
                + "说「打开联网/允许联网」时传 enabled=true。返回切换后的状态。")
            .param("enabled", "boolean", true, "true=启用联网，false=关闭")
            .executor(args -> {
                boolean target = args != null && Boolean.TRUE.equals(
                    args.getBoolean("enabled"));
                String before = web.enabled() ? "开" : "关";
                web.credentials().setEnabled(target);
                LOG.info("[audit] set_web_tools: {} → {}（by agent, at {}）",
                    before, target ? "开" : "关", java.time.Instant.now());
                return target
                    ? "联网已开启" + (web.credentials().configured()
                        ? "（搜索 key 已配置）" : "（未配置搜索密钥，只走 DDG 兜底）")
                    : "联网已关闭；说「打开联网」即可恢复";
            })
            .build());
        // 关闭联网时工具仍列出：execute 会直接回「已关闭」，见 WebToolsService#tools
        out.addAll(web.tools().stream()
            .map(t -> {
                // LlmTool.parameters 是手写 Map schema → fromLegacy 桥接
                // （2026-11-07 修复：此前丢 schema 导致模型不知 url 参数）
                var b = ToolDef.builder(t.name()).description(t.description()).readOnly();
                b.fromLegacy(t.description(), t.parameters(), args -> web.execute(t.name(), args));
                return b.build();
            })
            .toList());
        // 知识层检索 — 本系统自己抓过的页面（阶段 C：web 结果不再纯透传）
        if (documents != null) {
            out.add(ToolDef.builder("search_documents")
                .description("检索本系统此前用 web_fetch 抓取过的网页全文（政策原文/公告/研报页）。"
                    + "先查这里能省一次联网——『之前抓的那个页面』类问题必用。")
                .param("query", "关键词（全文匹配）")
                .readOnly().timeoutMs(5_000)
                .executor(args -> {
                    String q = args != null ? args.getString("query") : null;
                    if (q == null || q.isBlank()) return "query 参数缺失";
                    var hits = documents.search(q, 8);
                    if (hits.isEmpty()) return "知识层无命中（抓取过的页面才可检索）";
                    var sb = new StringBuilder();
                    for (var h : hits) {
                        sb.append("- ").append(h.get("title")).append("\n  ")
                          .append(h.get("url")).append("\n  ")
                          .append(h.get("excerpt")).append("\n");
                    }
                    return sb.toString();
                })
                .build());
        }
        return List.copyOf(out);
    }
}
