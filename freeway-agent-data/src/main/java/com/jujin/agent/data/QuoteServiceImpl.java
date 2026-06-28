package com.jujin.agent.data;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

public final class QuoteServiceImpl implements QuoteService {

    private final TencentQuoteClient tencent;
    private final MootdxClient mootdx;

    public QuoteServiceImpl(TencentQuoteClient tencent, MootdxClient mootdx) {
        this.tencent = Objects.requireNonNull(tencent, "tencent");
        this.mootdx = Objects.requireNonNull(mootdx, "mootdx");
    }

    @Override
    public GlobalQuote snapshot(String code) throws IOException, InterruptedException {
        return tencent.fetchOne(code, Market.CN);
    }

    @Override
    public Map<String, GlobalQuote> snapshotBatch(List<String> codes) throws IOException, InterruptedException {
        return tencent.fetch(codes, Market.CN);
    }

    @Override
    public List<MootdxClient.KLineEntry> kline(String code, MootdxClient.Period period, int count) throws IOException {
        return mootdx.kline(code, period, count);
    }

    @Override
    public List<BigDecimal> closes(String code, MootdxClient.Period period, int count) throws IOException {
        return mootdx.kline(code, period, count).stream()
            .map(MootdxClient.KLineEntry::close).toList();
    }
}
