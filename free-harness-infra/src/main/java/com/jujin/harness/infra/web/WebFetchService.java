package com.jujin.harness.infra.web;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.market.http.HttpClientFacade;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Web 抓取服务 — 双通道：DeepSeek Fetch（服务端抓，免 SSRF/反爬顾虑）为主，
 * 本地 HttpClientFacade 直连为兜底（带 SSRF 守卫）。
 *
 * <p>吸收自 Tianshu `web-fetch/fetch-core.ts` 的管线骨架与 `net/ssrf.ts` 的守卫，
 * 与 solon-ai `WebfetchTalent` 的输出约定（正文 + 元数据行）。本地渲染（Playwright）
 * 割舍——SPA/反爬页由 DeepSeek Fetch 服务端覆盖。</p>
 */
public final class WebFetchService {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(WebFetchService.class);

    public static final int MAX_CHARS = 50_000;
    private static final int MAX_RESPONSE_BYTES = 5 * 1024 * 1024; // solon-ai 同值
    private static final Pattern HTML_TITLE_RE = Pattern.compile(
        "<title[^>]*>(.*?)</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    public record FetchResult(String title, String content, long bytes, String via, boolean fromCache) {}

    private final HttpClientFacade http;
    private final String deepseekApiKey;
    private final String deepseekBase;

    public WebFetchService(HttpClientFacade http, String deepseekApiKey, String deepseekBase) {
        this.http = http;
        this.deepseekApiKey = deepseekApiKey != null && !deepseekApiKey.isBlank() ? deepseekApiKey : null;
        this.deepseekBase = (deepseekBase != null && !deepseekBase.isBlank()
            ? deepseekBase.strip().replaceAll("/+$", "") : "https://api.deepseek.com");
    }

    /**
     * 抓取单个 URL。通道序：DeepSeek Fetch（可用时）→ 本地直连（SSRF 校验后）。
     * 内容统一截断到 {@link #MAX_CHARS}。
     */
    public FetchResult fetch(String url, long timeoutMs) throws Exception {
        SsrfGuard.assertPublicUrl(url);  // 双通道共用 URL 白名单语义：内网/保留段一律拒绝
        if (deepseekApiKey != null) {
            try {
                return fetchViaDeepSeek(url, timeoutMs);
            } catch (Exception e) {
                // 服务端抓取被目标站拒绝(403)/无内容(404)时落穿本地直连——
                // 轮次 3 修复 H4：落穿可接受但必须留痕（key 失效/配额耗尽时此前零日志）
                LOG.warn("deepseek fetch failed, falling back to direct: {} ({})", e.getMessage(), url);
            }
        }
        return fetchDirect(url, timeoutMs);
    }

    /** DeepSeek 服务端抓取：返回 markdown 正文，无 SSRF 暴露面。 */
    private FetchResult fetchViaDeepSeek(String url, long timeoutMs) throws Exception {
        String body = JsonUtils.toJson(Map.of("url", url));
        var req = java.net.http.HttpRequest.newBuilder()
            .uri(java.net.URI.create(SearchCredentials.endpoint(deepseekBase, "/v1/tools/fetch")))
            .timeout(java.time.Duration.ofMillis(Math.max(1_000, timeoutMs)))
            .header("Content-Type", "application/json")
            .header("Authorization", "Bearer " + deepseekApiKey)
            .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();
        var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) throw new IllegalStateException("fetch HTTP " + resp.statusCode());
        JsonObject obj = JsonUtils.parseObject(resp.body());
        if (obj == null) throw new IllegalStateException("empty fetch response");
        String content = obj.getString("content");
        if (content == null || content.isBlank()) throw new IllegalStateException("no content");
        return new FetchResult(
            orTitle(obj.getString("title"), url),
            truncate(content), content.length(), "deepseek-fetch", false);
    }

    /** 本地直连兜底：SSRF 校验 + 体积上限 + HTML→文本。 */
    private FetchResult fetchDirect(String url, long timeoutMs) throws Exception {
        var req = java.net.http.HttpRequest.newBuilder()
            .uri(java.net.URI.create(url))
            .timeout(java.time.Duration.ofMillis(Math.max(1_000, timeoutMs)))
            .header("User-Agent", com.jujin.harness.market.DataUtils.UA)
            .GET()
            .build();
        var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() != 200) throw new IllegalStateException("HTTP " + resp.statusCode());
        byte[] raw = resp.body();
        if (raw.length > MAX_RESPONSE_BYTES) throw new IllegalStateException("响应超 5MB 上限");

        String text = new String(raw, detectCharset(resp));
        String contentType = resp.headers().firstValue("content-type").orElse("");
        if (contentType.contains("json")) {
            return new FetchResult(orTitle(null, url), truncate(text), raw.length, "direct-json", false);
        }
        String extracted = contentType.contains("html") ? htmlToText(text) : text.strip();
        if (extracted.isBlank()) throw new IllegalStateException("无可提取正文");
        String title = htmlToTitle(text);
        return new FetchResult(orTitle(title, url), truncate(extracted), raw.length, "direct", false);
    }

    // ── HTML → 文本（最小转换，吸收 solon-ai WebfetchTalent 的 text 语义）──

    private static final Pattern SCRIPT_STYLE_RE = Pattern.compile(
        "<(script|style)[^>]*>.*?</\\1>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern BLOCK_TAG_RE = Pattern.compile(
        "</?(p|div|br|h[1-6]|li|tr|table|section|article)[^>]*>", Pattern.CASE_INSENSITIVE);
    private static final Pattern TAG_RE = Pattern.compile("<[^>]+>");

    static String htmlToText(String html) {
        String s = SCRIPT_STYLE_RE.matcher(html).replaceAll(" ");
        s = BLOCK_TAG_RE.matcher(s).replaceAll("\n");
        s = TAG_RE.matcher(s).replaceAll("");
        s = s.replace("&nbsp;", " ").replace("&amp;", "&")
            .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'");
        // 压缩空行
        s = s.replaceAll("[ \\t]+", " ").replaceAll("\\n{3,}", "\n\n");
        return s.strip();
    }

    static String htmlToTitle(String html) {
        var m = HTML_TITLE_RE.matcher(html);
        if (m.find()) {
            String t = TAG_RE.matcher(m.group(1)).replaceAll("").strip();
            return t.length() > 200 ? t.substring(0, 200) : t;
        }
        return null;
    }

    private static java.nio.charset.Charset detectCharset(java.net.http.HttpResponse<byte[]> resp) {
        String ct = resp.headers().firstValue("content-type").orElse("");
        var m = Pattern.compile("charset=([\\w-]+)", Pattern.CASE_INSENSITIVE).matcher(ct);
        if (m.find()) {
            try { return java.nio.charset.Charset.forName(m.group(1)); }
            catch (Exception ignored) {}
        }
        return StandardCharsets.UTF_8;
    }

    private static String truncate(String s) {
        return s.length() <= MAX_CHARS ? s : s.substring(0, MAX_CHARS) + "\n\n[... 已截断至 " + MAX_CHARS + " 字符]";
    }

    private static String orTitle(String t, String url) {
        return (t != null && !t.isBlank()) ? t : url;
    }
}
