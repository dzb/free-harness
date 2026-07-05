package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Client for 同花顺 Fuyao (mobile) API — 概念板块及行业板块数据.
 *
 * <p>Provides stock concept-sector tags and industry classification
 * from 同花顺's own taxonomy, which differs from East Money's categories.
 * Uses the publicly accessible mobile API at basic.10jqka.com.cn/fuyao.
 * Zero auth required.
 */
public final class FuyaoClient {

    private static final String CONCEPT_API =
        "https://basic.10jqka.com.cn/fuyao/f10_stock_index/concept/v1/stock_concept_list";
    private static final String INDUSTRY_API =
        "https://basic.10jqka.com.cn/fuyao/f10_stock_index/industry/v1/stock_industry";
    private static final Logger LOG = LoggerFactory.getLogger(FuyaoClient.class);

    private final HttpClient http;

    public FuyaoClient() {
        this.http = DataUtils.HTTP;
    }

    /** A concept sector tag from 同花顺 classification. */
    public record ConceptTag(String name, String code) {}

    /** Industry sector info. */
    public record IndustrySector(String name, String code) {}

    /**
     * Fetch concept-sector tags for a stock (e.g. "新能源汽车", "人工智能").
     *
     * @param code  A-share stock code, e.g. "600519" or "002131"
     * @return list of concept tags, empty if none found
     */
    public List<ConceptTag> fetchConcepts(String code) throws IOException, InterruptedException {
        String marketId = resolveMarketId(code);
        String url = CONCEPT_API + "?market_id=" + marketId
            + "&code=" + code + "&locale=zh_CN";
        return parseConcepts(fetchJson(url));
    }

    /**
     * Fetch industry sector info for a stock.
     *
     * @param code A-share stock code
     * @return industry info, null if not found
     */
    public IndustrySector fetchIndustry(String code) throws IOException, InterruptedException {
        String marketId = resolveMarketId(code);
        String url = INDUSTRY_API + "?market_id=" + marketId
            + "&code=" + code + "&locale=zh_CN";
        return parseIndustry(fetchJson(url));
    }

    // ── HTTP ─────────────────────────────────────────────────

    private JsonObject fetchJson(String url) throws IOException, InterruptedException {
        var req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://basic.10jqka.com.cn/")
            .header("Accept", "application/json, text/plain, */*")
            .timeout(Duration.ofSeconds(10))
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            LOG.warn("Fuyao returned {} for {}", resp.statusCode(), url);
            return null;
        }
        return JsonUtils.parseObject(resp.body());
    }

    // ── Parsers ──────────────────────────────────────────────

    private List<ConceptTag> parseConcepts(JsonObject root) {
        var results = new ArrayList<ConceptTag>();
        if (root == null) return results;
        try {
            // Try common response structures
            // 1. Direct data.stock_concept_list array
            JsonObject data = root.getObject("data");
            if (data != null) {
                JsonArray list = data.getArray("stock_concept_list");
                if (list != null) {
                    for (int i = 0; i < list.size(); i++) {
                        var item = list.getObject(i);
                        if (item == null) continue;
                        results.add(new ConceptTag(
                            item.getString("concept_name"),
                            item.getString("concept_code")
                        ));
                    }
                    if (!results.isEmpty()) return results;
                }
            }
            // 2. Direct stock_concept_list at root
            JsonArray direct = root.getArray("stock_concept_list");
            if (direct != null) {
                for (int i = 0; i < direct.size(); i++) {
                    var item = direct.getObject(i);
                    if (item == null) continue;
                    results.add(new ConceptTag(
                        item.getString("concept_name"),
                        item.getString("concept_code")
                    ));
                }
            }
        } catch (Exception e) {
            LOG.warn("Failed to parse Fuyao concepts: {}", e.getMessage());
        }
        return results;
    }

    private IndustrySector parseIndustry(JsonObject root) {
        if (root == null) return null;
        try {
            JsonObject data = root.getObject("data");
            if (data == null) return null;
            JsonObject ind = data.getObject("stock_industry");
            if (ind == null) ind = data.getObject("industry");
            if (ind != null) {
                return new IndustrySector(
                    ind.getString("industry_name"),
                    ind.getString("industry_code")
                );
            }
        } catch (Exception e) {
            LOG.warn("Failed to parse Fuyao industry: {}", e.getMessage());
        }
        return null;
    }

    // ── Formatting ───────────────────────────────────────────

    /** Format concept tags for LLM prompt context. */
    public static String formatConcepts(List<ConceptTag> tags) {
        if (tags == null || tags.isEmpty()) return "";
        var sb = new StringBuilder("=== 同花顺概念板块 ===\n");
        for (var t : tags) {
            sb.append("- ").append(t.name());
            if (t.code() != null && !t.code().isBlank())
                sb.append(" (").append(t.code()).append(")");
            sb.append("\n");
        }
        return sb.toString();
    }

    /** Format industry sector info. */
    public static String formatIndustry(IndustrySector sector) {
        if (sector == null) return "";
        return "=== 同花顺行业板块 ===\n- " + sector.name()
            + (sector.code() != null && !sector.code().isBlank()
                ? " (" + sector.code() + ")" : "") + "\n";
    }

    // ── Helpers ──────────────────────────────────────────────

    private static String resolveMarketId(String code) {
        if (code.startsWith("6")) return "17";   // SSE (Shanghai)
        if (code.startsWith("8")) return "151";  // BSE (Beijing)
        return "33";                              // SZSE (Shenzhen)
    }
}
