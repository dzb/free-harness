package com.jujin.agent.data;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** Unified quote facade across data sources — returns GlobalQuote for all markets. */
public interface QuoteService {

    /** Real-time snapshot for a single A-share stock. */
    GlobalQuote snapshot(String code) throws IOException, InterruptedException;

    /** Batch real-time snapshots for A-share stocks. */
    Map<String, GlobalQuote> snapshotBatch(List<String> codes) throws IOException, InterruptedException;

    /** Daily K-line from mootdx (A-share only). */
    List<MootdxClient.KLineEntry> kline(String code, MootdxClient.Period period, int count) throws IOException;

    /** Latest K-line close prices (for quick MA computation). */
    List<BigDecimal> closes(String code, MootdxClient.Period period, int count) throws IOException;
}
