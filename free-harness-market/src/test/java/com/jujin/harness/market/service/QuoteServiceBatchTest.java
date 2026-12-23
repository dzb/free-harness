package com.jujin.harness.market.service;

import com.jujin.harness.market.collect.CollectSettings;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.StockQuote;
import com.jujin.harness.market.health.SourceHealth;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 批量报价链：腾讯批量 → 新浪真批量 → 逐码兜底（2026-11-21）。
 *
 * <p>背景：腾讯 WAF/熔断时 {@code /api/quotes/batch} 直接 {@code {}}，而 batch_quotes
 * 工具也就"无报价数据"。现在批量失败不再整批抛错，按"能拿到几只返回几只"降级。
 * 取数口全部注入（不触网）。
 */
class QuoteServiceBatchTest {

    @BeforeEach
    void reset() {
        CollectSettings.setTencentDisabled(false);
        SourceHealth.resetForTests();
    }

    @AfterEach
    void restore() {
        CollectSettings.setTencentDisabled(false);
        SourceHealth.resetForTests();
    }

    private static StockQuote quote(String code, String price, String source) {
        return StockQuote.builder(StockIdentity.of(code, Market.CN))
            .name(code).curPrice(new BigDecimal(price))
            .lastClose(new BigDecimal(price)).volume(1000).amount(BigDecimal.TEN)
            .timestamp(Instant.now()).source(source).build();
    }

    private static Map<String, StockQuote> all(List<String> codes, String source) {
        var m = new LinkedHashMap<String, StockQuote>();
        for (String c : codes) m.put(c, quote(c, "10", source));
        return m;
    }

    private static QuoteService.BatchFn failTencent() {
        return codes -> { throw new IOException("tencent WAF"); };
    }

    // ── 主线 ────────────────────────────────────────────────

    @Test
    void tencentEmptyFallsBackToSinaBatch() throws Exception {
        var sinaCalls = new ArrayList<List<String>>();
        var singleCalls = new AtomicInteger();
        var svc = QuoteService.forTests(
            codes -> Map.of(),   // 腾讯熔断/空返（旧版到此为止 → 整批 {}）
            codes -> { sinaCalls.add(List.copyOf(codes)); return all(codes, "sina"); },
            code -> { singleCalls.incrementAndGet(); return null; });

        var out = svc.snapshotBatch(List.of("600519", "000333", "601318"));

        assertEquals(3, out.size(), "三只都必须有报价");
        assertEquals("sina", out.get("600519").source());
        assertEquals(List.of(List.of("600519", "000333", "601318")), sinaCalls,
            "新浪批量一次覆盖全部未命中代码");
        assertEquals(0, singleCalls.get(), "新浪批量已全覆盖，不得再逐码");
        assertEquals(List.of("600519", "000333", "601318"), List.copyOf(out.keySet()),
            "输出保持输入顺序");
    }

    @Test
    void tencentThrowFallsBackToSinaAndRecordsHealth() throws Exception {
        var svc = QuoteService.forTests(failTencent(),
            codes -> all(codes, "sina"), code -> null);

        var out = svc.snapshotBatch(List.of("600519", "000333"));

        assertEquals(2, out.size());
        assertTrue(SourceHealth.snapshot().stream().anyMatch(r ->
            "tencent".equals(r.get("source")) && "quote_batch".equals(r.get("op"))
                && ((Number) r.get("consecutiveFails")).intValue() == 1),
            "腾讯批量失败必须如实记健康台账");
        assertTrue(SourceHealth.snapshot().stream().anyMatch(r ->
            "sina".equals(r.get("source")) && "quote_batch".equals(r.get("op"))
                && ((Number) r.get("samples")).intValue() == 1),
            "新浪批量成功也必须记一笔");
    }

    @Test
    void partialTencentHitOnlyAsksSinaForMissing() throws Exception {
        var sinaCalls = new ArrayList<List<String>>();
        var svc = QuoteService.forTests(
            codes -> Map.of("600519", quote("600519", "1460", "tencent")),
            codes -> { sinaCalls.add(List.copyOf(codes)); return all(codes, "sina"); },
            code -> null);

        var out = svc.snapshotBatch(List.of("600519", "000333", "601318"));

        assertEquals("tencent", out.get("600519").source(), "腾讯已拿到的不要被新浪覆盖");
        assertEquals("sina", out.get("000333").source());
        assertEquals(List.of(List.of("000333", "601318")), sinaCalls, "只对未命中 code 请求新浪");
    }

    @Test
    void sinaBatchFailureFallsBackToPerCodeChain() throws Exception {
        var singleCalls = new ArrayList<String>();
        var svc = QuoteService.forTests(
            codes -> Map.of(),
            codes -> { throw new IOException("sina HTTP 456"); },
            code -> { singleCalls.add(code); return quote(code, "9", "sina"); });

        var out = svc.snapshotBatch(List.of("600519", "000333"));

        assertEquals(2, out.size(), "逐码兜底仍能拿到报价");
        assertEquals("sina", out.get("000333").source());
        assertEquals(List.of("600519", "000333"), singleCalls);
        assertTrue(SourceHealth.snapshot().stream().anyMatch(r ->
            "sina".equals(r.get("source")) && "quote_batch".equals(r.get("op"))
                && ((Number) r.get("consecutiveFails")).intValue() == 1),
            "新浪批量失败也要记健康");
    }

    @Test
    void perCodeFallbackIsCapped() throws Exception {
        var codes = new ArrayList<String>();
        for (int i = 0; i < 15; i++) codes.add(String.format("%06d", 600000 + i));
        var singleCalls = new AtomicInteger();
        var svc = QuoteService.forTests(
            codesIn -> Map.of(),
            codesIn -> { throw new IOException("sina down"); },
            code -> { singleCalls.incrementAndGet(); return quote(code, "9", "sina"); });

        var out = svc.snapshotBatch(codes);

        assertEquals(QuoteService.MAX_PER_CODE_FALLBACK, singleCalls.get(),
            "逐码兜底必须有只数上限（不只是时间预算）");
        assertEquals(QuoteService.MAX_PER_CODE_FALLBACK, out.size(), "拿到几只返回几只");
    }

    @Test
    void allSourcesFailingReturnsEmptyWithoutThrowing() throws Exception {
        var svc = QuoteService.forTests(
            codes -> { throw new IOException("tencent down"); },
            codes -> { throw new IOException("sina down"); },
            code -> { throw new IOException("per-code down"); });

        var out = assertDoesNotThrow(() -> svc.snapshotBatch(List.of("600519", "000333")));

        assertTrue(out.isEmpty());
    }

    @Test
    void tencentDisabledSkipsTencentBatchButUsesSina() throws Exception {
        CollectSettings.setTencentDisabled(true);
        var tencentCalls = new AtomicInteger();
        var svc = QuoteService.forTests(
            codes -> { tencentCalls.incrementAndGet(); return all(codes, "tencent"); },
            codes -> all(codes, "sina"),
            code -> null);

        var out = svc.snapshotBatch(List.of("600519", "000333"));

        assertEquals(0, tencentCalls.get(), "运维禁用腾讯时不得发请求");
        assertEquals("sina", out.get("600519").source());
    }

    @Test
    void emptyInputReturnsEmpty() throws Exception {
        var svc = QuoteService.forTests(codes -> Map.of(), codes -> Map.of(), code -> null);
        assertTrue(svc.snapshotBatch(List.of()).isEmpty());
        assertTrue(svc.snapshotBatch(null).isEmpty());
    }

    /** 无价（curPrice==null）视为未命中，交给下一路——不能当"取到了"短路。 */
    @Test
    void quoteWithoutPriceIsTreatedAsMissing() throws Exception {
        var noPrice = StockQuote.builder(StockIdentity.of("600519", Market.CN))
            .name("x").timestamp(Instant.now()).source("tencent").build();
        var svc = QuoteService.forTests(
            codes -> Map.of("600519", noPrice),
            codes -> all(codes, "sina"),
            code -> null);

        var out = svc.snapshotBatch(List.of("600519"));

        assertEquals("sina", out.get("600519").source());
    }
}
