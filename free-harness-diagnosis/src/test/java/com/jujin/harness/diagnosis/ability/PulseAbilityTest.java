package com.jujin.harness.diagnosis.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockQuote;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * get_pulse：行情三件套 + 最近诊断 / 无诊断分支 / 无报价分支。
 */
class PulseAbilityTest {

    /**
     * 隔离全局源状态：degraded 判定会读 TencentRateLimiter 的冷却与 SourceHealth 的失败计数，
     * 同 JVM 内其它用例（RateWaitTest/StickySourceTest 等）制造的封控会泄漏进来，
     * 导致「degraded 应为 false」的断言随执行顺序偶发失败。
     */
    @BeforeEach
    void resetGlobalSourceState() {
        com.jujin.harness.market.client.TencentRateLimiter.INSTANCE.resetForTests();
        com.jujin.harness.market.health.SourceHealth.resetForTests();
    }

    private static StockQuote quote(String code, long volume, String source) {
        var q = StockQuote.builder(com.jujin.harness.market.StockIdentity.of(code, Market.CN))
            .name("贵州茅台")
            .curPrice(new BigDecimal("1460"))
            .lastClose(new BigDecimal("1440"))
            .volume(volume)
            .amount(volume > 0 ? new BigDecimal("1000000") : BigDecimal.ZERO)
            // 用"现在"而不是写死日期：degraded 的判定含"数据是否落后于今天"，
            // 写死 2026-11-20 会让用例在第二天起永久失败（CI 上真实发生）。
            .timestamp(Instant.now())
            .source(source)
            .build();
        return q;
    }

    private static Map<String, Object> diag(String decision, int confidence, int position) {
        return Map.of("decision", decision, "confidence", confidence, "position", position,
            "timestamp", "2026-11-19T09:30:00Z", "date", "2026-11-19");
    }

    private static com.jujin.freeway.commons.json.JsonObject parse(PulseAbility a, String code) {
        return JsonUtils.parseObject(a.pulse(code));
    }

    @Test
    void pulseCarriesQuoteAndLastDiagnosis() {
        var a = PulseAbility.withSources(
            code -> quote(code, 1000, "tencent"),
            (code, limit) -> List.of(diag("BUY", 72, 15)),
            code -> Optional.empty());

        var m = parse(a, "600519");
        assertEquals("600519", m.getString("code"));
        assertEquals("贵州茅台", m.getString("name"));
        assertEquals(0, new BigDecimal("1460").compareTo(m.get("price") instanceof Number n
            ? new BigDecimal(n.toString()) : BigDecimal.ZERO));
        assertNotNull(m.get("changePct"));
        assertEquals("tencent", m.getString("source"));
        assertEquals(com.jujin.harness.market.TimeUtils.nowCn().toString(), m.getString("asOf"),
            "asOf 取行情时间戳（CN 日期）");
        assertEquals(false, m.getBoolean("degraded"));
        assertNull(m.getString("degradedReason"));

        var last = m.getObject("lastDiagnosis");
        assertNotNull(last);
        assertEquals("BUY", last.getString("decision"));
        assertEquals("2026-11-19T09:30:00Z", last.getString("at"));
        assertNull(m.getString("hint"), "已有诊断时不需要 hint");
    }

    @Test
    void noDiagnosisYieldsNullAndHint() {
        var a = PulseAbility.withSources(
            code -> quote(code, 1000, "tencent"),
            (code, limit) -> List.of(),
            code -> Optional.empty());

        var m = parse(a, "600519");
        assertNull(m.get("lastDiagnosis"));
        assertTrue(m.getString("hint").contains("run_diagnosis"));
    }

    @Test
    void sinaFallbackIsDegradedAndHonest() {
        var a = PulseAbility.withSources(
            code -> quote(code, 1000, "sina"),
            (code, limit) -> List.of(),
            code -> Optional.empty());

        var m = parse(a, "600519");
        assertEquals("sina", m.getString("source"));
        assertEquals(true, m.getBoolean("degraded"));
        assertTrue(m.getString("degradedReason").contains("服务源不是首选"),
            m.getString("degradedReason"));
    }

    @Test
    void suspendedUsesLastLocalTradingDayAsAsOf() {
        // 停牌：腾讯也回当前时间，成交量/额都是 0 → asOf 必须回退到本地最后交易日
        var a = PulseAbility.withSources(
            code -> quote(code, 0, "tencent"),
            (code, limit) -> List.of(),
            code -> Optional.of(LocalDate.of(2026, 10, 12)));

        var m = parse(a, "600519");
        assertEquals("2026-10-12", m.getString("asOf"));
    }

    @Test
    void noQuoteIsDegradedWithoutBannedWording() {
        var a = PulseAbility.withSources(
            code -> null,
            (code, limit) -> List.of(diag("HOLD", 50, 5)),
            code -> Optional.empty());

        var m = parse(a, "600519");
        assertEquals(true, m.getBoolean("degraded"));
        assertNotNull(m.getObject("lastDiagnosis"), "没报价也要给最近诊断");
        String json = JsonUtils.toJson(m);
        assertFalse(json.contains("不可用"),
            "成功结果不得含「不可用」（AgentRunner.classifyOutcome 会判失败）: " + json);
    }
}
