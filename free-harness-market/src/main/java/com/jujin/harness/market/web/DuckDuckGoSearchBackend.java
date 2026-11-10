package com.jujin.harness.market.web;

import com.jujin.harness.market.http.AgentHttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * DuckDuckGo HTML 抓取后端 — 零配置兜底（无 key 时链的唯一成员）。
 *
 * <p>抓 {@code html.duckduckgo.com/html/?q=...} 结果页，正则提取结果块。
 * DDG 结果标题/摘要为 HTML 实体编码，做最小实体解码；无 summary/date/authority。</p>
 */
public final class DuckDuckGoSearchBackend implements SearchBackend {

    public static final String NAME = "ddg";
    private static final Pattern RESULT_RE = Pattern.compile(
        "<a rel=\"nofollow\" class=\"result__a\" href=\"([^\"]+)\">(.*?)</a>.*?"
        + "class=\"result__snippet\"[^>]*>(.*?)</a>", Pattern.DOTALL);
    private static final Pattern TAG_RE = Pattern.compile("<[^>]+>");
    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36";

    private final AgentHttpClient http;

    public DuckDuckGoSearchBackend(AgentHttpClient http) {
        this.http = http;
    }

    @Override public String name() { return NAME; }

    @Override public boolean isAvailable() { return true; }  // 零配置

    @Override public List<SearchResult> search(String query, int count, long timeoutMs) throws Exception {
        String url = "https://html.duckduckgo.com/html/?q="
            + java.net.URLEncoder.encode(query, java.nio.charset.StandardCharsets.UTF_8);
        var req = java.net.http.HttpRequest.newBuilder()
            .uri(java.net.URI.create(url))
            .timeout(java.time.Duration.ofMillis(Math.max(1_000, timeoutMs)))
            .header("User-Agent", UA)
            .GET()
            .build();
        var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
        if (resp.statusCode() != 200)
            throw new IllegalStateException("ddg HTTP " + resp.statusCode());
        return parse(resp.body(), count);
    }

    List<SearchResult> parse(String html, int count) {
        var out = new ArrayList<SearchResult>();
        Matcher m = RESULT_RE.matcher(html);
        while (m.find() && out.size() < count) {
            String rawUrl = htmlDecode(m.group(1));
            String link = extractRealUrl(rawUrl);
            if (link == null) continue;
            String title = stripTags(m.group(2));
            String snippet = stripTags(m.group(3));
            if (title.isBlank()) continue;
            out.add(new SearchResult(title, link, snippet, null, null, null, null, null));
        }
        return out;
    }

    /** DDG 的 /l/?uddg= 跳转链接解出真实 URL；直链原样返回。 */
    static String extractRealUrl(String raw) {
        if (raw.startsWith("//")) raw = "https:" + raw;
        if (!raw.startsWith("http")) return null;
        int uddg = raw.indexOf("uddg=");
        if (raw.contains("duckduckgo.com/l/") && uddg >= 0) {
            try {
                String tail = raw.substring(uddg + 5);
                int amp = tail.indexOf('&');
                if (amp >= 0) tail = tail.substring(0, amp);
                return java.net.URLDecoder.decode(tail, java.nio.charset.StandardCharsets.UTF_8);
            } catch (Exception e) { return null; }
        }
        return raw;
    }

    private static String stripTags(String s) {
        String t = TAG_RE.matcher(s == null ? "" : s).replaceAll("");
        return htmlDecode(t).strip();
    }

    /** 最小实体解码 — 结果展示够用，不做完整 HTML 解析。 */
    static String htmlDecode(String s) {
        return s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#x27;", "'").replace("&#39;", "'")
            .replace("&nbsp;", " ");
    }
}
