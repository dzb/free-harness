package com.jujin.harness.app.ops;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.app.profile.InvestorProfile;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.StockQuote;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** 自检三件 + 画像/批量报价：返回形状、截断、无画像分支、codes 数量校验。 */
class OpsAbilityTest {

    @org.junit.jupiter.api.BeforeEach
    void resetHealth() {
        com.jujin.harness.market.client.TencentRateLimiter.INSTANCE.resetForTests();
        com.jujin.harness.market.health.SourceHealth.resetForTests();
    }

    private static ToolDef tool(OpsAbility a, String name, Ability.Bindings run) {
        return a.tools(run).stream().filter(t -> name.equals(t.name())).findFirst().orElseThrow();
    }

    private static OpsAbility with(OpsAbility.Deps deps) { return new OpsAbility(deps); }

    private static OpsAbility emptyDeps() {
        return with(new OpsAbility.Deps() {
            @Override public Map<String, String> healthChecks() { return Map.of("server", "ok"); }
            @Override public Map<String, Object> metricsReport() { return Map.of(); }
            @Override public Optional<Map<String, Object>> factorSummary(String code) { return Optional.empty(); }
            @Override public Optional<Map<String, Object>> profile(String userId) { return Optional.empty(); }
            @Override public Map<String, StockQuote> quotes(List<String> codes) { return Map.of(); }
        });
    }

    // ── get_health ──────────────────────────────────────────

    @Test
    void healthTruncatesAt20AndCountsTotal() throws Exception {
        var checks = new LinkedHashMap<String, String>();
        for (int i = 0; i < 25; i++) checks.put("c" + i, "ok");
        var a = with(new OpsAbility.Deps() {
            @Override public Map<String, String> healthChecks() { return checks; }
            @Override public Map<String, Object> metricsReport() { return Map.of(); }
            @Override public Optional<Map<String, Object>> factorSummary(String c) { return Optional.empty(); }
            @Override public Optional<Map<String, Object>> profile(String u) { return Optional.empty(); }
            @Override public Map<String, StockQuote> quotes(List<String> c) { return Map.of(); }
        });
        var m = JsonUtils.parseObject(tool(a, "get_health", Ability.Bindings.NONE)
            .execute(JsonUtils.parseObject("{}")));
        assertEquals("up", m.getString("overall"));
        assertEquals(OpsAbility.maxChecks(), m.getArray("checks").size());
        assertEquals(25, m.getInt("checksTotal").intValue());
    }

    @Test
    void healthOverallDegradedAndDown() throws Exception {
        var degraded = with(depsWithHealth(Map.of("server", "ok", "news_cache", "empty")));
        var m1 = JsonUtils.parseObject(tool(degraded, "get_health", Ability.Bindings.NONE)
            .execute(JsonUtils.parseObject("{}")));
        assertEquals("degraded", m1.getString("overall"));

        var down = with(depsWithHealth(Map.of("server", "ok", "kline_store", "empty")));
        var m2 = JsonUtils.parseObject(tool(down, "get_health", Ability.Bindings.NONE)
            .execute(JsonUtils.parseObject("{}")));
        assertEquals("down", m2.getString("overall"), "本地K线不可用 → down");
    }

    private static OpsAbility.Deps depsWithHealth(Map<String, String> checks) {
        return new OpsAbility.Deps() {
            @Override public Map<String, String> healthChecks() { return checks; }
            @Override public Map<String, Object> metricsReport() { return Map.of(); }
            @Override public Optional<Map<String, Object>> factorSummary(String c) { return Optional.empty(); }
            @Override public Optional<Map<String, Object>> profile(String u) { return Optional.empty(); }
            @Override public Map<String, StockQuote> quotes(List<String> c) { return Map.of(); }
        };
    }

    @Test
    void healthSurvivesCheckFailure() throws Exception {
        var a = with(new OpsAbility.Deps() {
            @Override public Map<String, String> healthChecks() { throw new IllegalStateException("boom"); }
            @Override public Map<String, Object> metricsReport() { return Map.of(); }
            @Override public Optional<Map<String, Object>> factorSummary(String c) { return Optional.empty(); }
            @Override public Optional<Map<String, Object>> profile(String u) { return Optional.empty(); }
            @Override public Map<String, StockQuote> quotes(List<String> c) { return Map.of(); }
        });
        var m = JsonUtils.parseObject(tool(a, "get_health", Ability.Bindings.NONE)
            .execute(JsonUtils.parseObject("{}")));
        assertEquals("down", m.getString("overall"));
        assertTrue(m.getString("error").contains("boom"));
    }

    // ── get_metrics ─────────────────────────────────────────

    @Test
    void metricsCompactPicksSlowestAndRates() throws Exception {
        var adapters = new LinkedHashMap<String, Object>();
        adapters.put("a", Map.of("count", 10, "avgMs", 5, "minMs", 1, "maxMs", 9));
        adapters.put("b", Map.of("count", 10, "avgMs", 500, "minMs", 100, "maxMs", 900));
        adapters.put("c", Map.of("count", 10, "avgMs", 50, "minMs", 1, "maxMs", 99));
        adapters.put("d", Map.of("count", 10, "avgMs", 200, "minMs", 1, "maxMs", 400));
        var raw = new LinkedHashMap<String, Object>();
        raw.put("uptime", "1h");
        raw.put("diagnosis", Map.of("total", 10, "success", 8, "failed", 2,
            "successRate", 0.8, "lastDurationMs", 1234));
        raw.put("cache", Map.of("hitRate", 0.9, "totalHits", 1, "totalMisses", 1,
            "byType", Map.of("big", "payload")));
        raw.put("adapters", adapters);
        raw.put("llm", Map.of("tokensUsed", 100, "estimatedCost", "$0.10", "cacheHitPercent", 75));
        var a = with(new OpsAbility.Deps() {
            @Override public Map<String, String> healthChecks() { return Map.of(); }
            @Override public Map<String, Object> metricsReport() { return raw; }
            @Override public Optional<Map<String, Object>> factorSummary(String c) { return Optional.empty(); }
            @Override public Optional<Map<String, Object>> profile(String u) { return Optional.empty(); }
            @Override public Map<String, StockQuote> quotes(List<String> c) { return Map.of(); }
        });
        var out = tool(a, "get_metrics", Ability.Bindings.NONE)
            .execute(JsonUtils.parseObject("{}"));
        var m = JsonUtils.parseObject(out);
        assertEquals("1h", m.getString("uptime"));
        assertEquals(0.2, ((Number) m.getObject("diagnosis").get("errorRate")).doubleValue(), 1e-9);
        assertEquals(0.9, ((Number) m.get("cacheHitRate")).doubleValue(), 1e-9);
        assertEquals(4, m.getInt("adaptersTotal").intValue());
        var top = m.getArray("slowestTop3");
        assertEquals(3, top.size(), "只给 top3");
        assertEquals("b", top.getObject(0).getString("name"));
        assertEquals("d", top.getObject(1).getString("name"));
        assertEquals("c", top.getObject(2).getString("name"));
        assertTrue(m.getString("latencyNote").contains("无 p50/p95"));
        assertTrue(out.length() < 2048, "精简后应在 2KB 内: " + out.length());
        assertFalse(out.contains("totalHits"), "大字段不得带出");
    }

    // ── get_factors ─────────────────────────────────────────

    @Test
    void factorsReportAndMissing() throws Exception {
        var summary = new LinkedHashMap<String, Object>();
        summary.put("code", "600519");
        summary.put("factorVersion", 3);
        summary.put("factorGap", true);
        var a = with(new OpsAbility.Deps() {
            @Override public Map<String, String> healthChecks() { return Map.of(); }
            @Override public Map<String, Object> metricsReport() { return Map.of(); }
            @Override public Optional<Map<String, Object>> factorSummary(String c) {
                return "600519".equals(c) ? Optional.of(summary) : Optional.empty();
            }
            @Override public Optional<Map<String, Object>> profile(String u) { return Optional.empty(); }
            @Override public Map<String, StockQuote> quotes(List<String> c) { return Map.of(); }
        });
        var m = JsonUtils.parseObject(tool(a, "get_factors", Ability.Bindings.NONE)
            .execute(JsonUtils.parseObject("{\"code\":\"600519\"}")));
        assertEquals(3, m.getInt("factorVersion").intValue());
        assertEquals(true, m.getBoolean("factorGap"));

        String miss = tool(a, "get_factors", Ability.Bindings.NONE)
            .execute(JsonUtils.parseObject("{\"code\":\"000001\"}"));
        assertTrue(miss.contains("没有因子覆盖记录"), miss);
    }

    // ── get_profile ─────────────────────────────────────────

    @Test
    void profileAbsentSaysSetItUpWithoutGuidance() throws Exception {
        var a = emptyDeps();
        var m = JsonUtils.parseObject(tool(a, "get_profile", Ability.Bindings.of("userId", "u1"))
            .execute(JsonUtils.parseObject("{}")));
        assertEquals("none", m.getString("state"));
        assertTrue(m.getString("hint").contains("/profile"));
        assertFalse(m.getString("hint").contains("guidance"), "不得自己发起画像引导写流程");
    }

    @Test
    void profilePresentReturnsCompactFields() throws Exception {
        var now = LocalDateTime.of(2026, 11, 20, 9, 0);
        var p = new InvestorProfile("u1",
            InvestorProfile.RiskTolerance.BALANCED,
            InvestorProfile.InvestmentHorizon.LONG_TERM,
            InvestorProfile.InvestmentStyle.VALUE,
            new BigDecimal("100"), new BigDecimal("20"), now, now);
        var a = with(new OpsAbility.Deps() {
            @Override public Map<String, String> healthChecks() { return Map.of(); }
            @Override public Map<String, Object> metricsReport() { return Map.of(); }
            @Override public Optional<Map<String, Object>> factorSummary(String c) { return Optional.empty(); }
            @Override public Optional<Map<String, Object>> profile(String u) {
                return Optional.of(OpsAbility.profileMap(p));
            }
            @Override public Map<String, StockQuote> quotes(List<String> c) { return Map.of(); }
        });
        var m = JsonUtils.parseObject(tool(a, "get_profile", Ability.Bindings.of("userId", "u1"))
            .execute(JsonUtils.parseObject("{}")));
        assertEquals("VALUE", m.getString("style"));
        assertEquals("稳健型", m.getString("riskTolerance"));
        assertEquals("长期", m.getString("horizon"));
        assertEquals(0, new BigDecimal("100").compareTo(m.getBigDecimal("totalCapitalWan")));
    }

    // ── batch_quotes ────────────────────────────────────────

    @Test
    void batchQuotesValidatesCount() throws Exception {
        var a = emptyDeps();
        assertTrue(tool(a, "batch_quotes", Ability.Bindings.NONE)
            .execute(JsonUtils.parseObject("{\"codes\":[\"600519\"]}")).contains("2–20"));
        var many = new ArrayList<String>();
        for (int i = 0; i < 21; i++) many.add(String.format("%06d", 600000 + i));
        assertTrue(tool(a, "batch_quotes", Ability.Bindings.NONE)
            .execute(JsonUtils.parseObject(JsonUtils.toJson(Map.of("codes", many))))
            .contains("2–20"));
    }

    @Test
    void batchQuotesRowsCarryThreePiece() throws Exception {
        var q = StockQuote.builder(StockIdentity.of("600519", Market.CN))
            .name("贵州茅台").curPrice(new BigDecimal("1460"))
            .lastClose(new BigDecimal("1440"))
            .volume(1000).amount(new BigDecimal("1000"))
            .timestamp(Instant.now()).source("tencent").build();
        var a = with(new OpsAbility.Deps() {
            @Override public Map<String, String> healthChecks() { return Map.of(); }
            @Override public Map<String, Object> metricsReport() { return Map.of(); }
            @Override public Optional<Map<String, Object>> factorSummary(String c) { return Optional.empty(); }
            @Override public Optional<Map<String, Object>> profile(String u) { return Optional.empty(); }
            @Override public Map<String, StockQuote> quotes(List<String> c) { return Map.of("600519", q); }
        });
        var m = JsonUtils.parseObject(tool(a, "batch_quotes", Ability.Bindings.NONE)
            .execute(JsonUtils.parseObject("{\"codes\":[\"600519\",\"000001\"]}")));
        assertEquals(2, m.getInt("count").intValue());
        var first = m.getArray("stocks").getObject(0);
        assertEquals("600519", first.getString("code"));
        assertEquals("tencent", first.getString("source"));
        assertEquals(com.jujin.harness.market.TimeUtils.nowCn().toString(), first.getString("asOf"));
        assertEquals(false, first.getBoolean("degraded"));
        var second = m.getArray("stocks").getObject(1);
        assertEquals(true, second.getBoolean("degraded"), "无报价的代码如实标降级");
        assertTrue(second.getString("degradedReason").contains("无报价"));
    }

    /** 新浪兜底服务时：价格照给，但按「非首选源」标 degraded（不是失败）。 */
    @Test
    void batchQuotesSinaFallbackIsDegradedNotPreferred() throws Exception {
        com.jujin.harness.market.health.SourceHealth.resetForTests();
        var q = StockQuote.builder(StockIdentity.of("600519", Market.CN))
            .name("贵州茅台").curPrice(new BigDecimal("1460"))
            .lastClose(new BigDecimal("1440"))
            .volume(1000).amount(new BigDecimal("1000"))
            .timestamp(Instant.now()).source("sina").build();
        var a = with(new OpsAbility.Deps() {
            @Override public Map<String, String> healthChecks() { return Map.of(); }
            @Override public Map<String, Object> metricsReport() { return Map.of(); }
            @Override public Optional<Map<String, Object>> factorSummary(String c) { return Optional.empty(); }
            @Override public Optional<Map<String, Object>> profile(String u) { return Optional.empty(); }
            @Override public Map<String, StockQuote> quotes(List<String> c) { return Map.of("600519", q); }
        });
        var m = JsonUtils.parseObject(tool(a, "batch_quotes", Ability.Bindings.NONE)
            .execute(JsonUtils.parseObject("{\"codes\":[\"600519\",\"000333\"]}")));
        var first = m.getArray("stocks").getObject(0);
        assertEquals("sina", first.getString("source"));
        assertEquals(true, first.getBoolean("degraded"), "新浪不是首选源");
        assertTrue(first.getString("degradedReason").contains("首选是 tencent"),
            first.getString("degradedReason"));
        var second = m.getArray("stocks").getObject(1);
        assertEquals(true, second.getBoolean("degraded"), "缺失的代码仍如实标降级");
        com.jujin.harness.market.health.SourceHealth.resetForTests();
    }
}
