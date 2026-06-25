package com.jujin.freeway.agent.data;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/** Unified quote facade across data sources. */
public interface QuoteService {

    /** Real-time snapshot for a single stock (uses Tencent Finance). */
    StockQuote snapshot(String code) throws IOException, InterruptedException;

    /** Batch real-time snapshots. */
    Map<String, StockQuote> snapshotBatch(List<String> codes) throws IOException, InterruptedException;

    /** Daily K-line from mootdx. */
    List<MootdxClient.KLineEntry> kline(String code, MootdxClient.Period period, int count) throws IOException;

    /** Latest K-line close prices (for quick MA computation). */
    List<java.math.BigDecimal> closes(String code, MootdxClient.Period period, int count) throws IOException;
}
