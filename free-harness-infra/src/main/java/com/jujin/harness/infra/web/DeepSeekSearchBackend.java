package com.jujin.harness.infra.web;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.market.http.HttpClientFacade;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * DeepSeek Search API 后端（首选）— `POST {base}/v1/tools/search`（base 是站根；
 * 老配置 base 已含 `/v1` 时不重复拼，见 {@link SearchCredentials#endpoint}）。
 *
 * <p>与 LLM 同族接口但 base URL 独立配置（{@code SEARCH_API_BASE}，缺省
 * {@code https://api.deepseek.com}）：LLM base 可能指向第三方网关（实测 MiMo 网关
 * 不代理 search API），因此不与 LLM_BASE_URL 共用。凭据用 {@code SEARCH_API_KEY}；
 * <b>不再回退 LLM_API_KEY</b>（2026-11-19：拿 LLM 的 key 打搜索端点必然 401）。</p>
 *
 * <p>响应自带 rerank_score（≥1.5 优质）、authority（≥3 极权威）、date、summary
 * （600-800 字，DeepSeek 官方注明"给模型阅读"）——直接进结果行供分析师与 PM 加权。</p>
 */
public final class DeepSeekSearchBackend implements SearchBackend {

    public static final String NAME = "deepseek";
    private static final String DEFAULT_BASE = "https://api.deepseek.com";

    private final HttpClientFacade http;
    private final String apiKey;
    private final String baseUrl;
    /** 可用性探测缓存：null=未探测；true/false=探测结论（进程内缓存，404/401 后置 false）。 */
    private volatile Boolean available;

    public DeepSeekSearchBackend(HttpClientFacade http, String apiKey, String baseUrl) {
        this.http = http;
        this.apiKey = apiKey != null && !apiKey.isBlank() ? apiKey : null;
        this.baseUrl = (baseUrl != null && !baseUrl.isBlank()
            ? baseUrl.strip().replaceAll("/+$", "")
            : DEFAULT_BASE);
    }

    @Override public String name() { return NAME; }

    @Override public boolean isAvailable() {
        if (apiKey == null) return false;
        Boolean v = available;
        if (v == null) {
            // 探测 = 真实调用一次极小查询；404（网关不代理）/401（key 无效）→ 不可用。
            // 成功结果会正常返回给调用方（探测与首查合一，不浪费）。
            try {
                search("__probe__", 1, 10_000);
                v = true;
            } catch (ApiUnavailableException e) {
                v = false;
            } catch (Exception e) {
                // 网络/限流等临时故障不定论，下次再探
                return true;
            }
            available = v;
        }
        return v;
    }

    @Override public List<SearchResult> search(String query, int count, long timeoutMs) throws Exception {
        if (apiKey == null) throw new ApiUnavailableException("no key");
        String body = JsonUtils.toJson(new java.util.LinkedHashMap<String, Object>() {{
            put("query", query);
            put("count", Math.max(1, Math.min(count, 50)));
        }});
        var req = java.net.http.HttpRequest.newBuilder()
            .uri(java.net.URI.create(SearchCredentials.endpoint(baseUrl, "/v1/tools/search")))
            .timeout(java.time.Duration.ofMillis(Math.max(1_000, timeoutMs)))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + apiKey)
            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();
        var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() == 404 || resp.statusCode() == 401 || resp.statusCode() == 403)
            throw new ApiUnavailableException("HTTP " + resp.statusCode());
        if (resp.statusCode() != 200)
            throw new IllegalStateException("search HTTP " + resp.statusCode()
                + ": " + resp.body().substring(0, Math.min(200, resp.body().length())));
        return parse(resp.body());
    }

    /** 供 isAvailable 区分"端点不存在/key 无效"（永久）与临时网络故障。 */
    List<SearchResult> parse(String resp) throws Exception {
        JsonObject obj = JsonUtils.parseObject(resp);
        if (obj == null) throw new IllegalStateException("empty response");
        if (obj.get("error") != null) {
            String code = obj.getObject("error").getString("code");
            String msg = obj.getObject("error").getString("message");
            if ("authentication_error".equals(code) || "invalid_request_error".equals(code))
                throw new ApiUnavailableException(msg);
            throw new IllegalStateException("search error: " + msg);
        }
        JsonArray arr = obj.getArray("results");
        var out = new ArrayList<SearchResult>();
        if (arr != null) for (int i = 0; i < arr.size(); i++) {
            JsonObject r = arr.getObject(i);
            out.add(new SearchResult(
                r.getString("title"),
                r.getString("url"),
                r.getString("snippet"),
                r.getString("summary"),
                r.getString("date"),
                r.getString("site_name"),
                r.get("rerank_score") instanceof Number n ? n.doubleValue() : null,
                r.get("authority") instanceof Number n ? n.intValue() : null));
        }
        return out;
    }

    /** 端点/key 级不可用 — 链应永久跳过本后端（进程内）。 */
    public static final class ApiUnavailableException extends Exception {
        public ApiUnavailableException(String msg) { super(msg); }
    }
}
