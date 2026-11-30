package com.jujin.harness.app.boot;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.harness.app.ops.AdminAuth;
import com.jujin.harness.diagnosis.LlmCredentials;
import com.jujin.harness.infra.web.SearchCredentials;
import com.jujin.harness.kernel.AtomicWrite;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.http.HttpClientFacade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code /api/setup} 统一密钥/联网配置面（密钥闭环后端）。
 *
 * <p>四个端点：
 * <ul>
 *   <li>{@code GET /api/setup} — 统一状态（**只回脱敏值**）</li>
 *   <li>{@code GET /api/setup/models} — 探测 {@code {base}/models}（5s 超时，60s 缓存）</li>
 *   <li>{@code POST /api/setup/search} — 搜索凭据/后端链/联网开关（热生效 + 落盘）</li>
 *   <li>{@code POST /api/setup/test} — 连通性自检（llm | search | fetch），永不回显 key</li>
 * </ul>
 *
 * <p>鉴权：读端点 {@code admin.require}，写端点 {@code admin.requireStrict}（A16）。
 */
public final class SetupApiHandlers {

    private static final Logger LOG = LoggerFactory.getLogger(SetupApiHandlers.class);

    /** GET /api/setup — 统一状态（脱敏）。 */
    public static final class Status implements RouteHandler {
        private final LlmCredentials llm;
        private final SearchCredentials search;
        private final SymbolSource symbols;
        private final AdminAuth admin;

        public Status(@Inject LlmCredentials llm, @Inject SearchCredentials search,
                      @Inject SymbolSource symbols, @Inject AdminAuth admin) {
            this.llm = llm;
            this.search = search;
            this.symbols = symbols;
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            ctx.sendJson(200, buildStatus(llm, search, symbols));
        }
    }

    static Map<String, Object> buildStatus(LlmCredentials llm, SearchCredentials search,
                                           SymbolSource symbols) {
        var llmMap = new LinkedHashMap<String, Object>();
        llmMap.put("configured", llm != null && llm.configured());
        llmMap.put("masked", llm != null ? llm.masked() : null);
        llmMap.put("baseUrl", llm != null ? llm.baseUrl() : null);
        llmMap.put("fastModel", sym(symbols, "LLM_FAST_MODEL"));
        llmMap.put("deepModel", sym(symbols, "LLM_DEEP_MODEL"));

        var searchMap = new LinkedHashMap<String, Object>();
        searchMap.put("configured", search != null && search.configured());
        searchMap.put("masked", search != null ? search.masked() : null);
        searchMap.put("baseUrl", search != null ? search.baseUrl() : null);
        searchMap.put("backends", search != null ? search.backendList() : List.of());
        var providers = new ArrayList<Map<String, Object>>();
        boolean deepseek = search != null && search.configured();
        providers.add(Map.of("name", "deepseek", "configured", deepseek));
        providers.add(Map.of("name", "ddg", "configured", true));   // DDG 免密钥兜底
        searchMap.put("providers", providers);
        var effective = new ArrayList<String>();
        if (search != null) {
            for (String b : search.backendList()) {
                if ("deepseek".equals(b) && !deepseek) continue;
                if ("ddg".equals(b)) { effective.add("ddg"); continue; }
                if (deepseek) effective.add(b);
            }
        }
        searchMap.put("effective", effective);

        var out = new LinkedHashMap<String, Object>();
        out.put("llm", llmMap);
        out.put("search", searchMap);
        var webMap = new LinkedHashMap<String, Object>();
        webMap.put("enabled", search != null && search.enabled());
        webMap.put("authoritativeDomains", search != null ? search.authoritativeDomains() : List.of());
        webMap.put("source", search != null ? search.enabledSource() : "auto-key");
        out.put("webTools", webMap);
        return out;
    }

    private static String sym(SymbolSource symbols, String key) {
        return symbols != null ? symbols.resolve(key, "") : "";
    }

    /** GET /api/setup/models — 探测 {base}/models；失败 → readonly:false。 */
    public static final class Models implements RouteHandler {
        private final LlmCredentials llm;
        private final HttpClientFacade http;
        private final AdminAuth admin;
        private volatile List<String> cached;
        private volatile long cachedAt;
        private static final long TTL_MS = 60_000;

        public Models(@Inject LlmCredentials llm, @Inject HttpClientFacade http,
                      @Inject AdminAuth admin) {
            this.llm = llm;
            this.http = http;
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            if (llm == null || !llm.configured()) {
                ctx.sendJson(200, Map.of("readonly", false, "models", List.of(),
                    "error", "LLM 未配置：请在 /setup 配置 API Key"));
                return;
            }
            long now = System.currentTimeMillis();
            if (cached != null && now - cachedAt < TTL_MS) {
                ctx.sendJson(200, Map.of("readonly", true, "models", cached));
                return;
            }
            String base = llm.baseUrl() != null && !llm.baseUrl().isBlank()
                ? llm.baseUrl() : "https://api.deepseek.com/v1";
            String url = base.replaceAll("/+$", "") + "/models";
            try {
                var resp = http.send(HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer " + llm.apiKey())
                    .GET().build(), HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() != 200) {
                    ctx.sendJson(200, Map.of("readonly", false, "models", List.of(),
                        "error", classify(resp.statusCode(), "GET /models")));
                    return;
                }
                cached = parseModelIds(resp.body());
                cachedAt = now;
                ctx.sendJson(200, Map.of("readonly", true, "models", cached));
            } catch (java.net.http.HttpTimeoutException e) {
                ctx.sendJson(200, Map.of("readonly", false, "models", List.of(), "error", "timeout"));
            } catch (Exception e) {
                ctx.sendJson(200, Map.of("readonly", false, "models", List.of(),
                    "error", "other: " + e.getMessage()));
            }
        }
    }

    /** 从 {@code {data:[{id:...}]}} 提模型名（字段缺失容错，返回空表）。 */
    static List<String> parseModelIds(String body) {
        var out = new ArrayList<String>();
        try {
            var obj = JsonUtils.parseObject(body);
            var arr = obj != null ? obj.getArray("data") : null;
            if (arr == null) return out;
            for (int i = 0; i < arr.size(); i++) {
                var item = arr.getObject(i);
                String id = item != null ? item.getString("id") : null;
                if (id != null && !id.isBlank()) out.add(id);
            }
        } catch (Exception ignored) {
            // 解析失败按"拿不到模型列表"处理（UI 走可编辑输入框）
        }
        return out;
    }

    /** POST /api/setup/search — 搜索凭据/后端链/联网开关；空串或 clear=true 清除。 */
    /** 接受数组或逗号串；缺省返回 null（保持现值）。 */
    static String domainsArg(JsonObject body) {
        if (body == null) return null;
        var arr = body.getArray("authoritativeDomains");
        if (arr != null) {
            var sb = new StringBuilder();
            for (int i = 0; i < arr.size(); i++) {
                String v = arr.getString(i);
                if (v == null || v.isBlank()) continue;
                if (sb.length() > 0) sb.append(',');
                sb.append(v);
            }
            return sb.toString();
        }
        String csv = body.getString("authoritativeDomains");
        return csv != null && !csv.isBlank() ? csv : null;
    }

    /**
     * GET /api/settings/web — 联网研究设置（设置页承接面）。
     * 返回开关、来源、后端链与权威站点白名单；写入走 POST /api/settings/web。
     */
    public static final class WebStatus implements RouteHandler {
        private final SearchCredentials search;
        private final AdminAuth admin;

        public WebStatus(@Inject SearchCredentials search, @Inject AdminAuth admin) {
            this.search = search;
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.require(ctx)) return;
            var m = new LinkedHashMap<String, Object>();
            m.put("enabled", search.enabled());
            m.put("source", search.enabledSource());
            m.put("configured", search.configured());
            m.put("backends", search.backendList());
            m.put("authoritativeDomains", search.authoritativeDomains());
            m.put("defaultAuthoritativeDomains",
                List.of(SearchCredentials.DEFAULT_AUTHORITATIVE_DOMAINS.split(",")));
            ctx.sendJson(200, m);
        }
    }

    public static final class Search implements RouteHandler {
        private final SearchCredentials search;
        private final AdminAuth admin;

        public Search(@Inject SearchCredentials search, @Inject AdminAuth admin) {
            this.search = search;
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.requireStrict(ctx)) return;
            try {
                var body = JsonUtils.parseObject(ctx.bodyText());
                String apiKey = body != null ? body.getString("apiKey") : null;
                String baseUrl = body != null ? body.getString("baseUrl") : null;
                String backends = body != null ? body.getString("backends") : null;
                Boolean enabled = body != null ? body.getBoolean("enabled") : null;
                boolean clear = body != null && Boolean.TRUE.equals(body.getBoolean("clear"));
                String domainsCsv = domainsArg(body);
                if (baseUrl != null && !baseUrl.isBlank()
                    && !baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
                    ctx.sendJson(400, Map.of("error", "baseUrl 必须以 http:// 或 https:// 开头"));
                    return;
                }
                search.update(apiKey, baseUrl, backends, enabled, clear);
                if (domainsCsv != null) search.updateAuthoritativeDomains(domainsCsv);
                persist(apiKey, baseUrl, backends, enabled, clear, domainsCsv);
                LOG.info("[setup] search credentials updated (configured={}, enabled={}, backends={})",
                    search.configured(), search.enabled(), search.backends());
                ctx.sendJson(200, buildStatus(null, search, null));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", DataUtils.errorMessage(e)));
            }
        }

        /** 合并写回 config.json（保留其它键，原子写 0600）。 */
        private void persist(String apiKey, String baseUrl, String backends, Boolean enabled,
                             boolean clear, String domainsCsv) throws Exception {
            Path file = DataLayout.configJson();
            Map<String, Object> root = null;
            try {
                if (file != null && Files.exists(file)) {
                    var parsed = JsonUtils.parseObject(Files.readString(file));
                    if (parsed != null) root = new LinkedHashMap<>(parsed.toMap());
                }
            } catch (Exception e) {
                if (file != null && Files.exists(file)) {
                    Files.copy(file, file.resolveSibling("config.json.bak"),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            }
            if (root == null) root = new LinkedHashMap<>();
            if (clear) {
                root.put("SEARCH_API_KEY", "");
            } else if (apiKey != null) {
                // 终端括起粘贴会带上 ESC 控制序列；落盘前清洗，值被改动时只报长度
                String cleanKey = com.jujin.harness.kernel.ApiKeySanitizer.sanitize(apiKey);
                if (com.jujin.harness.kernel.ApiKeySanitizer.changed(apiKey, cleanKey)) {
                    LOG.warn("检测到 SEARCH_API_KEY 含控制字符已清理（原长 {} → 清理后 {}）",
                        apiKey.length(), cleanKey.length());
                }
                root.put("SEARCH_API_KEY", cleanKey);
            }
            if (baseUrl != null && !baseUrl.isBlank()) {
                root.put("SEARCH_API_BASE", SearchCredentials.normalizeBase(baseUrl));
            }
            if (backends != null && !backends.isBlank()) {
                root.put("WEB_SEARCH_BACKENDS", SearchCredentials.normalizeBackends(backends));
            }
            if (domainsCsv != null && !domainsCsv.isBlank()) {
                root.put("WEB_AUTHORITATIVE_DOMAINS", String.join(",", SearchCredentials.normalizeDomains(domainsCsv)));
            }
            // 三态落盘：显式 enabled 优先；否则「配了 key = 开 / 清空 = 关」（与内存判定同一口径）
            Boolean effective = enabled;
            if (effective == null) {
                if (clear) effective = Boolean.FALSE;
                else if (apiKey != null && !apiKey.isBlank()) effective = Boolean.TRUE;
            }
            if (effective != null) root.put("WEB_TOOLS_ENABLED", Boolean.toString(effective));
            AtomicWrite.write(file, JsonUtils.toJson(root));
            try {
                Files.setPosixFilePermissions(file,
                    java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            } catch (Exception ignored) {
                // 非 POSIX 文件系统跳过
            }
        }
    }

    /**
     * GET /api/setup/web-probe?q=… — 结构化联网自检（演示/排障用，不依赖模型选工具）。
     *
     * <p>关闭时**不发外网请求**，直接回 {@code enabled:false} + 文案。
     */
    public static final class WebProbe implements RouteHandler {
        private final com.jujin.harness.infra.web.WebToolsService web;
        private final AdminAuth admin;

        public WebProbe(@Inject com.jujin.harness.infra.web.WebToolsService web,
                        @Inject AdminAuth admin) {
            this.web = web;
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.requireStrict(ctx)) return;
            String q = null;
            try { q = com.jujin.harness.market.DataUtils.queryParam(ctx, "q"); }
            catch (Exception ignored) { }
            try {
                var r = web.probe(q, 1);
                var out = new LinkedHashMap<String, Object>();
                out.put("enabled", r.enabled());
                out.put("ok", r.ok());
                out.put("backend", r.backend());
                out.put("detail", r.detail());
                out.put("results", r.results());
                ctx.sendJson(200, out);
            } catch (Exception e) {
                ctx.sendJson(200, Map.of("enabled", web.enabled(), "ok", false,
                    "detail", "probe 失败: " + DataUtils.errorMessage(e), "results", List.of()));
            }
        }
    }

    /** POST /api/setup/test — 连通性自检；永不回显 key。 */
    public static final class Test implements RouteHandler {
        private final LlmCredentials llm;
        private final SearchCredentials search;
        private final HttpClientFacade http;
        private final AdminAuth admin;

        public Test(@Inject LlmCredentials llm, @Inject SearchCredentials search,
                    @Inject HttpClientFacade http, @Inject AdminAuth admin) {
            this.llm = llm;
            this.search = search;
            this.http = http;
            this.admin = admin;
        }

        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!admin.requireStrict(ctx)) return;
            String target = "llm";
            try {
                var body = JsonUtils.parseObject(ctx.bodyText());
                if (body != null && body.getString("target") != null) {
                    target = body.getString("target").strip().toLowerCase();
                }
            } catch (Exception ignored) {
                // 空 body 默认测 llm
            }
            long start = System.currentTimeMillis();
            try {
                var result = switch (target) {
                    case "search" -> probeSearch();
                    case "fetch" -> probeFetch();
                    case "llm" -> probeLlm();
                    default -> Map.<String, Object>of("ok", false, "detail", "未知 target: " + target);
                };
                var out = new LinkedHashMap<String, Object>(result);
                out.put("latencyMs", System.currentTimeMillis() - start);
                out.put("target", target);
                ctx.sendJson(200, out);
            } catch (Exception e) {
                ctx.sendJson(200, Map.of("ok", false,
                    "detail", "other: " + e.getMessage(),
                    "latencyMs", System.currentTimeMillis() - start, "target", target));
            }
        }

        private Map<String, Object> probeLlm() throws Exception {
            if (llm == null || !llm.configured()) {
                return Map.of("ok", false, "detail", "LLM 未配置：请在 /setup 配置 API Key");
            }
            String base = llm.baseUrl() != null && !llm.baseUrl().isBlank()
                ? llm.baseUrl() : "https://api.deepseek.com/v1";
            var resp = http.send(HttpRequest.newBuilder(
                    URI.create(base.replaceAll("/+$", "") + "/models"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + llm.apiKey())
                .GET().build(), HttpResponse.BodyHandlers.ofString());
            return verdict(resp.statusCode(), "GET /models");
        }

        private Map<String, Object> probeSearch() throws Exception {
            if (search == null || !search.configured()) {
                return Map.of("ok", false, "detail", "未配置搜索密钥（联网只走 DDG 兜底）");
            }
            var resp = http.send(HttpRequest.newBuilder(
                    URI.create(SearchCredentials.endpoint(search.baseUrl(), "/v1/tools/search")))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + search.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString("{\"query\":\"ping\",\"count\":1}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            var r = new LinkedHashMap<>(verdict(resp.statusCode(), "POST /v1/tools/search"));
            r.put("billing", "本次测试按 1 次搜索计费");
            return r;
        }

        private Map<String, Object> probeFetch() throws Exception {
            if (search == null || !search.configured()) {
                return Map.of("ok", false, "detail", "未配置搜索密钥（抓取将走本地直连）");
            }
            var resp = http.send(HttpRequest.newBuilder(
                    URI.create(SearchCredentials.endpoint(search.baseUrl(), "/v1/tools/fetch")))
                .timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + search.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString("{\"url\":\"https://example.com\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            return verdict(resp.statusCode(), "POST /v1/tools/fetch");
        }

        private static Map<String, Object> verdict(int status, String what) {
            if (status >= 200 && status < 300) {
                return Map.of("ok", true, "detail", "200 · " + what);
            }
            return Map.of("ok", false, "detail", classify(status, what));
        }
    }

    /** 错误分类（401 鉴权 / 404 端点不存在 / 429 限流 / 其余 other）。 */
    static String classify(int status, String what) {
        return switch (status) {
            case 401, 403 -> "401 鉴权失败（key 无效或无权限）";
            case 404 -> "404 端点不存在（网关可能不代理该接口）";
            case 429 -> "429 限流，请稍后重试";
            default -> "HTTP " + status + " · " + what;
        };
    }
}
