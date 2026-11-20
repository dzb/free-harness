package com.jujin.harness.market.ability;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.harness.market.StockQuote;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 停牌股 asOf：有成交 → 行情时间戳；无成交 → 本地 K 线最后交易日；
 * 本地也查不到 → 退回时间戳（由 SourceMeta 判落后）。
 */
class QuoteAsOfTest {

    private static StockQuote quote(long volume, BigDecimal amount, Instant ts) {
        return StockQuote.builder(StockIdentity.of("002717", "岭南股份", Market.CN))
            .curPrice(new BigDecimal("3.10"))
            .volume(volume).amount(amount)
            .timestamp(ts)
            .build();
    }

    private static final Instant TS = Instant.parse("2026-11-20T06:00:00Z");   // CN 2026-11-20

    @Test
    void tradedStockUsesQuoteTimestamp() {
        var asOf = QuotesAbility.asOfOf(quote(1000, new BigDecimal("5000"), TS),
            code -> java.util.Optional.of(LocalDate.of(2026, 10, 13)));
        assertEquals(LocalDate.of(2026, 11, 20), asOf, "有成交 → 用行情时间戳（不看本地）");
    }

    @Test
    void suspendedStockUsesLastKlineDate() {
        var asOf = QuotesAbility.asOfOf(quote(0, BigDecimal.ZERO, TS),
            code -> java.util.Optional.of(LocalDate.of(2026, 10, 13)));
        assertEquals(LocalDate.of(2026, 10, 13), asOf, "停牌 → 最后成交日");
    }

    @Test
    void suspendedStockWithoutLocalDataFallsBackToTimestamp() {
        var asOf = QuotesAbility.asOfOf(quote(0, BigDecimal.ZERO, TS),
            code -> java.util.Optional.empty());
        assertEquals(LocalDate.of(2026, 11, 20), asOf, "本地查不到 → 退回时间戳");
    }
}
