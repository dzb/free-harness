package com.jujin.freeway.agent.data;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;

public final class QuoteServiceImpl implements QuoteService {

    private final TencentQuoteClient tencent;
    private final MootdxClient mootdx;

    public QuoteServiceImpl(TencentQuoteClient tencent, MootdxClient mootdx) {
        this.tencent = Objects.requireNonNull(tencent, "tencent");
        this.mootdx = Objects.requireNonNull(mootdx, "mootdx");
    }

    @Override
    public StockQuote snapshot(String code) throws IOException, InterruptedException {
        return tencent.fetchOne(code);
    }

    @Override
    public Map<String, StockQuote> snapshotBatch(List<String> codes) throws IOException, InterruptedException {
        return tencent.fetch(codes);
    }

    @Override
    public List<MootdxClient.KLineEntry> kline(String code, MootdxClient.Period period, int count) throws IOException {
        return mootdx.kline(code, period, count);
    }

    @Override
    public List<BigDecimal> closes(String code, MootdxClient.Period period, int count) throws IOException {
        return mootdx.kline(code, period, count).stream()
            .map(MootdxClient.KLineEntry::close)
            .toList();
    }
}
