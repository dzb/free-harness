package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

/**
 * Fetches daily/weekly/monthly K-line from TickFlow API.
 *
 * <p>Free tier ({@code free-api.tickflow.org}) requires no API key and provides
 * daily/weekly/monthly K-line + instrument info for CN/US/HK markets.
 * Paid tier ({@code api.tickflow.org}) adds intraday, depth, real-time quotes,
 * and financials — set {@code TICKFLOW_API_KEY} env var to enable.
 */
public final class TickFlowClient {

    private static final Logger LOG = LoggerFactory.getLogger(TickFlowClient.class);
    private static final ZoneId UTC = ZoneOffset.UTC;

    private final HttpClient http;
    private final String baseUrl;
    private final String apiKey;

    public TickFlowClient() {
        this.http = DataUtils.HTTP;
        this.baseUrl = System.getenv().getOrDefault(
            "TICKFLOW_BASE_URL", "https://free-api.tickflow.org");
        this.apiKey = System.getenv("TICKFLOW_API_KEY");
    }

    /** A single K-line bar from TickFlow. */
    public record TickFlowKLine(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                                BigDecimal close, long volume, BigDecimal amount) implements KLineBar {}

    /**
     * Fetch K-line data for a single symbol.
     *
     * @param code   canonical code (e.g. "600519", "AAPL", "00700")
     * @param market target market
     * @param period TickFlow period string: "1d", "1w", "1M"
     * @param count  number of bars (max 10000)
     */
    public List<TickFlowKLine> fetch(String code, Market market, String period, int count)
            throws IOException, InterruptedException {
        String symbol = TickerNormalizer.toTickFlow(code, market);
        String url = baseUrl + "/v1/klines?symbol=" + symbol
            + "&period=" + period + "&count=" + Math.min(count, 10000);
        var req = requestBuilder(url).GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            LOG.debug("TickFlow {} returned HTTP {}", symbol, resp.statusCode());
            return List.of();
        }
        return parseKlineResponse(resp.body());
    }

    private HttpRequest.Builder requestBuilder(String url) {
        var builder = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(12));
        if (apiKey != null && !apiKey.isBlank()) {
            builder.header("x-api-key", apiKey);
        }
        return builder;
    }

    /** Parse TickFlow columnar JSON into TickFlowKLine list. */
    private List<TickFlowKLine> parseKlineResponse(String body) {
        try {
            JsonObject root = JsonUtils.parseObject(body);
            if (root == null) return List.of();
            JsonObject data = root.getObject("data");
            if (data == null) return List.of();

            JsonArray timestamps = data.getArray("timestamp");
            JsonArray opens = data.getArray("open");
            JsonArray highs = data.getArray("high");
            JsonArray lows = data.getArray("low");
            JsonArray closes = data.getArray("close");
            JsonArray volumes = data.getArray("volume");
            JsonArray amounts = data.getArray("amount");

            if (timestamps == null || opens == null) return List.of();

            int n = timestamps.size();
            List<TickFlowKLine> bars = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                long epochMs = timestamps.getLong(i);
                LocalDate date = Instant.ofEpochMilli(epochMs).atZone(UTC).toLocalDate();
                bars.add(new TickFlowKLine(
                    date,
                    bd(opens, i), bd(highs, i), bd(lows, i), bd(closes, i),
                    volumes != null ? volumes.getLong(i) : 0L,
                    amounts != null ? bd(amounts, i) : BigDecimal.ZERO
                ));
            }
            return List.copyOf(bars);
        } catch (Exception e) {
            LOG.debug("TickFlow parse error: {}", e.getMessage());
            return List.of();
        }
    }

    private static BigDecimal bd(JsonArray arr, int i) {
        if (arr == null || i >= arr.size()) return BigDecimal.ZERO;
        try { return arr.getBigDecimal(i); } catch (Exception e) { return BigDecimal.ZERO; }
    }
}
