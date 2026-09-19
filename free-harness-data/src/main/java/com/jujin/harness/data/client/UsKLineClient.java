package com.jujin.harness.data.client;

import com.jujin.harness.data.http.AgentHttpClient;
import com.jujin.harness.data.KLineBar;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.TickerNormalizer;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.time.Duration;
import java.time.format.DateTimeFormatter;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


/**
 * Fetches US stock daily K-line from Sina Finance.
 * Back to 1984. Returns OHLCV bars.
 */
public final class UsKLineClient {

    private static final String URL = "https://stock.finance.sina.com.cn/usstock/api/jsonp.php/var/US_MinKService.getDailyK";
    private static final Pattern JSONP_PAT = Pattern.compile("\\((.+)\\)", Pattern.DOTALL);
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final com.jujin.harness.data.http.AgentHttpClient http;

    public UsKLineClient() {
        this(com.jujin.harness.data.http.AgentHttpClient.defaultInstance());
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public UsKLineClient(com.jujin.harness.data.http.AgentHttpClient http) {
        this.http = http;
    }

    /** A single K-line bar. */
    public record UsKLine(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                          BigDecimal close, long volume) implements KLineBar {}

    /** Fetch daily K-line. Default 120 bars. */
    public List<UsKLine> fetch(String ticker) throws IOException, InterruptedException {
        return fetch(ticker, 120);
    }

    /** Fetch N most recent daily K-line bars. */
    public List<UsKLine> fetch(String ticker, int num) throws IOException, InterruptedException {
        String norm = TickerNormalizer.normalize(ticker, Market.US);
        if (norm.isEmpty()) throw new IllegalArgumentException("Invalid US ticker: " + ticker);
        var req = HttpRequest.newBuilder()
            .uri(URI.create(URL + "?symbol="
                + java.net.URLEncoder.encode(TickerNormalizer.toSourceUs(norm),
                    java.nio.charset.StandardCharsets.UTF_8)
                + "&num=" + num))
            .timeout(Duration.ofSeconds(12))
            .header("Referer", "https://finance.sina.com.cn/")
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        return parseJsonp(resp.body());
    }

    private List<UsKLine> parseJsonp(String body) {
        Matcher m = JSONP_PAT.matcher(body);
        if (!m.find()) return List.of();
        String json = m.group(1);
        // Sina returns array of arrays sometimes, or array of objects
        List<UsKLine> bars = new ArrayList<>();
        try {
            JsonArray arr = JsonUtils.parseArray(json);
            if (arr == null) return List.of();
            for (int i = 0; i < arr.size(); i++) {
                JsonObject item = arr.getObject(i);
                if (item == null) continue;
                String d = item.getString("d");
                if (d == null || d.isBlank()) continue;
                bars.add(new UsKLine(
                    LocalDate.parse(d, DATE_FMT),
                    bd(item.getString("o")),
                    bd(item.getString("h")),
                    bd(item.getString("l")),
                    bd(item.getString("c")),
                    lng(item.getString("v"))
                ));
            }
        } catch (Exception e) { return List.of(); }
        bars.sort(Comparator.comparing(UsKLine::date));
        return List.copyOf(bars);
    }

    private static BigDecimal bd(String s) {
        if (s == null || s.isBlank()) return BigDecimal.ZERO;
        return new BigDecimal(s);
    }
    private static long lng(String s) {
        if (s == null || s.isBlank()) return 0L;
        return Long.parseLong(s);
    }
}
