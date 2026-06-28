package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;

/**
 * Fetches stock-related discussion posts from Xueqiu (雪球) public API.
 * No auth required for basic search.
 */
public final class XueqiuClient {

    private static final String SEARCH_URL =
        "https://xueqiu.com/query/v1/search/web/search.json";

    private static final Logger LOG = LoggerFactory.getLogger(XueqiuClient.class);

    private final HttpClient http;

    public XueqiuClient() {
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(8))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    }

    /** A single post from Xueqiu. */
    public record XueqiuPost(String title, String text, String user, String date, int replyCount) {}

    /**
     * Search for stock-related posts. Returns up to 15 most recent.
     * Query is typically the stock name + code.
     */
    public List<XueqiuPost> search(String query) throws IOException, InterruptedException {
        String encoded = URLEncoder.encode(query, StandardCharsets.UTF_8);
        String url = SEARCH_URL + "?q=" + encoded + "&count=15";
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("User-Agent", DataUtils.UA)
            .header("Accept", "application/json")
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        return parse(resp.body());
    }

    private List<XueqiuPost> parse(String body) {
        List<XueqiuPost> posts = new ArrayList<>();
        try {
            JsonObject root = JsonUtils.parseObject(body);
            if (root == null) return posts;
            var list = root.getArray("list");
            if (list == null) return posts;
            for (int i = 0; i < Math.min(list.size(), 15); i++) {
                JsonObject item = list.getObject(i);
                if (item == null) continue;
                String title = nvs(item, "title");
                String text = nvs(item, "text");
                if (text.isBlank()) text = nvs(item, "description");
                if (title.isBlank() && text.isBlank()) continue;
                posts.add(new XueqiuPost(
                    title,
                    text.length() > 300 ? text.substring(0, 300) : text,
                    nvs(item, "username"),
                    nvs(item, "created_at"),
                    item.getInt("reply_count") != null ? item.getInt("reply_count") : 0));
            }
        } catch (Exception e) { LOG.warn("Failed to parse Xueqiu response: {}", e.getMessage()); }
        return posts;
    }

    private static String nvs(JsonObject obj, String key) {
        if (obj == null) return "";
        String v = obj.getString(key);
        return v != null ? v : "";
    }

    /** Format posts for LLM consumption. */
    public static String formatPosts(List<XueqiuPost> posts) {
        if (posts.isEmpty()) return "";
        var sb = new StringBuilder("雪球社区讨论 (最近" + posts.size() + "条):\n");
        for (var p : posts) {
            sb.append("[").append(p.user()).append("] ");
            if (!p.title().isBlank()) sb.append(p.title()).append(" — ");
            sb.append(p.text());
            if (p.replyCount() > 0) sb.append(" (").append(p.replyCount()).append("回复)");
            sb.append("\n");
        }
        return sb.toString();
    }
}
