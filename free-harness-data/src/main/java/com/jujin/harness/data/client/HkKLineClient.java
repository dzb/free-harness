package com.jujin.harness.data.client;

import com.jujin.harness.data.DataUtils;
import com.jujin.harness.data.http.AgentHttpClient;
import com.jujin.harness.data.KLineBar;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.TickerNormalizer;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;


/**
 * Fetches HK stock daily K-line from Yahoo Finance chart API (v8).
 * Zero auth/crumb required for the v8 chart endpoint.
 *
 * Also works for US stocks as a secondary K-line source.
 */
public final class HkKLineClient {

    private static final String URL = "https://query2.finance.yahoo.com/v8/finance/chart/";
    private static final ZoneId HK_ZONE = ZoneId.of("Asia/Hong_Kong");

    private final com.jujin.harness.data.http.AgentHttpClient http;

    public HkKLineClient() {
        this(com.jujin.harness.data.http.AgentHttpClient.defaultInstance());
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public HkKLineClient(com.jujin.harness.data.http.AgentHttpClient http) {
        this.http = http;
    }

    /** A single K-line bar. */
    public record HkKLine(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                          BigDecimal close, long volume) implements KLineBar {}

    /**
     * Fetch daily K-line from Yahoo.
     * @param yahooSymbol Yahoo symbol: "0700.HK" for HK, "AAPL" for US
     * @param range "1mo", "3mo", "6mo", "1y", "5y", "max"
     */
    public List<HkKLine> fetch(String yahooSymbol, String range) throws IOException, InterruptedException {
        var req = HttpRequest.newBuilder()
            .uri(URI.create(URL + yahooSymbol + "?interval=1d&range=" + range))
            .timeout(Duration.ofSeconds(15))
                .header("User-Agent", DataUtils.UA)
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new IOException("Yahoo chart API error " + resp.statusCode());
        }
        return parse(resp.body());
    }

    /** Fetch daily K-line for a HK code (auto-converts to Yahoo symbol). */
    public List<HkKLine> fetchHk(String code, String range) throws IOException, InterruptedException {
        String norm = TickerNormalizer.normalize(code, Market.HK);
        if (norm.isEmpty()) throw new IllegalArgumentException("Invalid HK code: " + code);
        return fetch(TickerNormalizer.toYahoo(norm, Market.HK), range);
    }

    private List<HkKLine> parse(String body) {
        JsonObject root = JsonUtils.parseObject(body);
        JsonObject chart = root.getObject("chart");
        if (chart == null) return List.of();
        JsonArray results = chart.getArray("result");
        if (results == null || results.size() == 0) return List.of();
        JsonObject result = results.getObject(0);

        JsonArray timestamps = result.getArray("timestamp");
        if (timestamps == null) return List.of();

        JsonObject indicators = result.getObject("indicators");
        if (indicators == null) return List.of();
        JsonArray quotes = indicators.getArray("quote");
        if (quotes == null || quotes.size() == 0) return List.of();
        JsonObject quote = quotes.getObject(0);

        JsonArray opens = quote.getArray("open");
        JsonArray highs = quote.getArray("high");
        JsonArray lows = quote.getArray("low");
        JsonArray closes = quote.getArray("close");
        JsonArray volumes = quote.getArray("volume");

        List<HkKLine> bars = new ArrayList<>();
        for (int i = 0; i < timestamps.size(); i++) {
            Long ts = timestamps.getLong(i);
            if (ts == null || ts == 0L) continue;
            BigDecimal open = jbd(opens, i);
            BigDecimal high = jbd(highs, i);
            BigDecimal low = jbd(lows, i);
            BigDecimal close = jbd(closes, i);
            if (close == null) continue;
            long vol = jlng(volumes, i);
            bars.add(new HkKLine(
                Instant.ofEpochSecond(ts).atZone(HK_ZONE).toLocalDate(),
                open != null ? open : close,
                high != null ? high : close,
                low != null ? low : close,
                close, vol
            ));
        }
        return List.copyOf(bars);
    }

    private static BigDecimal jbd(JsonArray arr, int i) {
        if (arr == null || i >= arr.size()) return null;
        Object v = arr.get(i);
        if (v == null || v.toString().equals("null")) return null;
        try {
            return new BigDecimal(v.toString()).setScale(2, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) { return null; }
    }
    private static long jlng(JsonArray arr, int i) {
        if (arr == null || i >= arr.size()) return 0L;
        Object v = arr.get(i);
        if (v == null || v.toString().equals("null")) return 0L;
        try { return Long.parseLong(v.toString()); } catch (NumberFormatException e) { return 0L; }
    }
}
