package com.jujin.harness.market.client;

import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.http.HttpClientFacade;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * Fetches global financial news from Cailian Press (财联社 cls.cn).
 * Zero auth, direct HTTP, faster than East Money for breaking news.
 */
public final class CailianPressClient {

    private static final String URL = "https://www.cls.cn/nodeapi/telegraphList";
    private final com.jujin.harness.market.http.HttpClientFacade http;

    public CailianPressClient() {
        this(com.jujin.harness.market.http.HttpClientFacade.defaultInstance());
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public CailianPressClient(com.jujin.harness.market.http.HttpClientFacade http) {
        this.http = http;
    }

    public record CailianArticle(String title, String content, String time) {}

    public List<CailianArticle> fetch(int limit) throws IOException, InterruptedException {
        String url = URL + "?rn=" + limit + "&page=1";
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://www.cls.cn/")
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        return parse(resp.body(), limit);
    }

    private List<CailianArticle> parse(String body, int limit) {
        List<CailianArticle> results = new ArrayList<>();
        try {
            JsonObject root = JsonUtils.parseObject(body);
            if (root == null) return results;
            JsonObject data = root.getObject("data");
            if (data == null) return results;
            JsonArray arr = data.getArray("roll_data");
            if (arr == null) return results;
            for (int i = 0; i < Math.min(arr.size(), limit); i++) {
                JsonObject item = arr.getObject(i);
                if (item == null) continue;
                String title = nvs(item, "title");
                String content = nvs(item, "content");
                if (title.isBlank() && content.isBlank()) continue;
                long ctime = item.getLong("ctime") != null ? item.getLong("ctime") : 0L;
                String time = ctime > 0
                    ? Instant.ofEpochSecond(ctime).atZone(ZoneId.of("Asia/Shanghai"))
                        .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
                    : "";
                results.add(new CailianArticle(title,
                    content.length() > 200 ? content.substring(0, 200) : content, time));
            }
        } catch (Exception ignored) {}
        return results;
    }

    private static String nvs(JsonObject obj, String key) {
        if (obj == null) return "";
        String v = obj.getString(key);
        return v != null ? v : "";
    }

    public static String format(List<CailianArticle> articles) {
        if (articles.isEmpty()) return "";
        var sb = new StringBuilder("财联社快讯 (最近" + articles.size() + "条):\n");
        for (var a : articles)
            sb.append("[").append(a.time()).append("] ").append(a.title())
              .append(a.content().isBlank() ? "" : " — " + a.content()).append("\n");
        return sb.toString();
    }
}
