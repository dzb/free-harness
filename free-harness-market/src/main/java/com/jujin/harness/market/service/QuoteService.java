package com.jujin.harness.market.service;

import com.jujin.harness.market.client.FundamentalsClient;
import com.jujin.harness.market.client.TencentQuoteClient;
import com.jujin.harness.market.GlobalQuote;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class QuoteService {

    private final TencentQuoteClient tencent;
    private final FundamentalsClient fundamentals;

    @com.jujin.freeway.ioc.annotation.Inject
    public QuoteService(TencentQuoteClient tencent, FundamentalsClient fundamentals) {
        this.tencent = Objects.requireNonNull(tencent, "tencent");
        this.fundamentals = Objects.requireNonNull(fundamentals, "fundamentals");
    }

    public GlobalQuote snapshot(String code) throws IOException, InterruptedException {
        return enrichTtm(tencent.fetchOne(StockIdentity.of(code, Market.CN)));
    }

    public Map<String, GlobalQuote> snapshotBatch(List<String> codes) throws IOException, InterruptedException {
        var quotes = tencent.fetch(codes, Market.CN);
        quotes.replaceAll((k, v) -> enrichTtm(v));
        return quotes;
    }

    /** Compute TTM PE from quarterly financial data (A-share only). */
    private GlobalQuote enrichTtm(GlobalQuote q) {
        if (q == null || q.curPrice() == null || q.market() != Market.CN) return q;
        BigDecimal ttmEps = fundamentals.computeTtmEps(q.code());
        if (ttmEps == null || ttmEps.signum() == 0) return q;
        BigDecimal peTtm = q.curPrice().divide(ttmEps, 2, java.math.RoundingMode.HALF_UP);
        return GlobalQuote.builder(StockIdentity.of(q.code(), q.market()))
            .name(q.name()).curPrice(q.curPrice()).lastClose(q.lastClose())
            .open(q.open()).high(q.high()).low(q.low())
            .volume(q.volume()).amount(q.amount())
            .pe(q.pe()).peTtm(peTtm).pb(q.pb())
            .marketCap(q.marketCap()).eps(q.eps()).dividendYield(q.dividendYield())
            .high52w(q.high52w()).low52w(q.low52w())
            .totalValue(q.totalValue()).circulateValue(q.circulateValue())
            .turnover(q.turnover()).highLimit(q.highLimit()).lowLimit(q.lowLimit())
            .changePct(q.changePct()).timestamp(q.timestamp()).source(q.source())
            .build();
    }
}
