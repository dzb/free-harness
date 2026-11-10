package com.jujin.harness.market.web;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.market.http.AgentHttpClient;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Web 工具门面 — 组装搜索后端链与抓取服务，产出 ghost 网关工具对
 * （{@code web_search} / {@code web_fetch}）供诊断 agent 调用。
 *
 * <p>配置：
 * <ul>
 *   <li>{@code WEB_SEARCH_BACKENDS} — 逗号分隔后端序（deepseek,ddg,bocha,tavily），
 *       缺省 {@code deepseek,ddg}；Unavailable 的后端运行时自动跳过</li>
 *   <li>{@code SEARCH_API_BASE} — DeepSeek search/fetch 端点（缺省官方，与 LLM_BASE_URL 解耦）</li>
 *   <li>{@code SEARCH_API_KEY} — 回退 {@code LLM_API_KEY}</li>
 *   <li>{@code WEB_TOOLS_ENABLED} — 总开关（缺省 true；web_fetch 对 LLM 决定的 URL 发起网络请求，
 *       关闭即整组下线）</li>
 * </ul></p>
 */
public final class WebToolsService {

    public static final String TOOL_WEB_SEARCH = "web_search";
    public static final String TOOL_WEB_FETCH = "web_fetch";

    private final boolean enabled;
    private final SearchChain searchChain;
    private final WebFetchService fetchService;
    private final DocumentKnowledgeIndex documents;

    /** 容器构造（@Symbol 级联：SEARCH_API_KEY 缺省回退 LLM_API_KEY 由 ConfigBootstrap 补全层处理）。 */
    @Inject
    public WebToolsService(
        AgentHttpClient http,
        @com.jujin.freeway.ioc.annotation.Symbol("${WEB_SEARCH_BACKENDS:deepseek,ddg}") String searchBackends,
        @com.jujin.freeway.ioc.annotation.Symbol("${SEARCH_API_KEY:}") String searchApiKey,
        @com.jujin.freeway.ioc.annotation.Symbol("${SEARCH_API_BASE:https://api.deepseek.com}") String searchApiBase,
        @com.jujin.freeway.ioc.annotation.Symbol("${WEB_TOOLS_ENABLED:true}") boolean enabled,
        DocumentKnowledgeIndex documents
    ) {
        this.enabled = enabled;
        this.fetchService = new WebFetchService(http, searchApiKey, searchApiBase);
        this.searchChain = buildChain(http, searchBackends, searchApiKey, searchApiBase);
        this.documents = documents;
    }

    private static SearchChain buildChain(AgentHttpClient http, String searchBackends,
                                          String searchApiKey, String searchApiBase) {
        var chain = new ArrayList<SearchBackend>();
        String order = searchBackends != null && !searchBackends.isBlank()
            ? searchBackends.strip().toLowerCase() : "deepseek,ddg";
        for (String name : order.split(",")) {
            String n = name.strip();
            if (n.isEmpty()) continue;
            switch (n) {
                case DeepSeekSearchBackend.NAME ->
                    chain.add(new DeepSeekSearchBackend(http, searchApiKey, searchApiBase));
                case DuckDuckGoSearchBackend.NAME -> chain.add(new DuckDuckGoSearchBackend(http));
                // bocha/tavily 等凭据后端在此扩展（isAvailable() 检查各自 key）
                default -> { /* 未知后端名忽略 — 配置容错 */ }
            }
        }
        if (chain.isEmpty()) chain.add(new DuckDuckGoSearchBackend(http));
        return new SearchChain(chain, 15_000);
    }

    public boolean enabled() { return enabled; }

    // ── ghost 网关工具声明（LlmClient.Tool 兼容形状）──────────

    public List<LlmTool> tools() {
        if (!enabled) return List.of();
        return List.of(
            new LlmTool(TOOL_WEB_SEARCH,
                "联网搜索。用于核验财经信息的可核验性：政策原文（site:csrc.gov.cn）、公司公告、"
                    + "行业数据、时效过滤（after:2026-09-01）。返回标题/URL/摘要/权威度。",
                Map.of("type", "object",
                    "properties", Map.of(
                        "query", Map.of("type", "string",
                            "description", "搜索词；支持 site:/-site:/lang:/after:/before:/\"...\" 操作符"),
                        "count", Map.of("type", "integer",
                            "description", "返回条数 1-20，缺省 8")),
                    "required", List.of("query"))),
            new LlmTool(TOOL_WEB_FETCH,
                "抓取单个 URL 的网页正文（文本/markdown）。用于阅读搜索结果原文、"
                    + "政策全文、公告页。内网地址会被拒绝。",
                Map.of("type", "object",
                    "properties", Map.of(
                        "url", Map.of("type", "string", "description", "完整 URL（http/https）")),
                    "required", List.of("url"))));
    }

    /** LlmClient.Tool 形状的最小载体 — 统一工具形状前的兼容桥——调用方一律经 ToolDef.fromLegacy 转换。 */
    public record LlmTool(String name, String description, Map<String, Object> parameters) {}

    // ── 执行（ghost 网关的 tool_call 分发目标）──────────────

    /** 分发一次工具调用。返回文本内容（直接进 LLM 上下文）。 */
    public String execute(String toolName, JsonObject args) throws Exception {
        if (!enabled) return "web 工具已禁用（WEB_TOOLS_ENABLED=false）";
        return switch (toolName) {
            case TOOL_WEB_SEARCH -> executeSearch(args);
            case TOOL_WEB_FETCH -> executeFetch(args);
            default -> "Unknown tool: " + toolName;
        };
    }

    private String executeSearch(JsonObject args) throws Exception {
        String query = str(args, "query");
        if (query == null || query.isBlank()) return "query 参数缺失";
        int count = intOr(args, "count", 8);
        if (count < 1) count = 1;
        if (count > 20) count = 20;

        SearchChain.ChainResult r = searchChain.run(query, count);
        if (!r.results().isEmpty()) return formatResults(r.backend(), r.results(), false);
        if (r.offTopicFallback() != null) {
            return formatResults(r.offTopicFallback().backend(), r.offTopicFallback().results(), true)
                + "\n\n请调整查询词重试或改用其他数据源。";
        }
        var errs = new StringBuilder();
        for (var e : r.errors()) errs.append("  - ").append(e.backend()).append(": ").append(e.message()).append('\n');
        return "所有搜索后端均无结果。\n失败明细:\n" + errs;
    }

    private String executeFetch(JsonObject args) throws Exception {
        String url = str(args, "url");
        if (url == null || url.isBlank()) return "url 参数缺失";
        try {
            WebFetchService.FetchResult r = fetchService.fetch(url.strip(), 30_000);
            // 阶段 C：fetch 全文沉淀知识层（fail-soft，可检索复用）
            if (documents != null)
                documents.index(url.strip(), r.title(), r.content(), r.via());
            var sb = new StringBuilder("URL：").append(url)
                .append("\n标题：").append(r.title() != null ? r.title() : "")
                .append("\n通道：").append(r.via())
                .append("\n正文字符：").append(r.content().length())
                .append("\n\n").append(r.content());
            return sb.toString();
        } catch (SsrfGuard.SsrfException e) {
            return "URL 被拒绝: " + e.getMessage();
        }
    }

    static String formatResults(String backend, List<SearchBackend.SearchResult> results,
                                boolean lowConfidence) {
        var sb = new StringBuilder();
        if (lowConfidence) sb.append("⚠ 低置信兜底（结果与查询相关性存疑）\n");
        sb.append("来源: ").append(backend).append('\n');
        int i = 1;
        for (var r : results) {
            sb.append(i++).append(". [").append(r.title()).append("](").append(r.url()).append(")\n   ");
            String snippet = r.summary() != null && !r.summary().isBlank() ? r.summary() : r.snippet();
            sb.append(snippet != null ? snippet : "");
            if (r.siteName() != null || r.date() != null) {
                sb.append("（")
                  .append(r.siteName() != null ? r.siteName() : "").append(' ')
                  .append(r.date() != null ? r.date() : "").append('）');
            }
            if (r.authority() != null && r.authority() >= 3) sb.append(" [极权威]");
            if (r.rerankScore() != null && r.rerankScore() >= 1.5) sb.append(" [优质]");
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String str(JsonObject o, String key) {
        return o != null ? o.getString(key) : null;
    }

    private static int intOr(JsonObject o, String key, int def) {
        if (o == null) return def;
        try {
            Object v = o.get(key);
            return v instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(v));
        } catch (Exception e) { return def; }
    }

    /** 供测试：解析 search 响应（防回归锚点）。 */
    static List<SearchBackend.SearchResult> parseDeepSeek(String resp) throws Exception {
        return new DeepSeekSearchBackend(AgentHttpClient.defaultInstance(), "k", null).parse(resp);
    }
}
