package com.jujin.harness.diagnosis;
import com.jujin.harness.diagnosis.DiagnosisResult.Decision;

import com.jujin.harness.market.client.FundamentalsClient;
import com.jujin.harness.market.client.NewsClient;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockIdentity;
import com.jujin.freeway.ioc.annotation.Inject;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs diagnosis as-of each historical date, using only data available
 * up to that point. Requires {@link DiagnosisGraph#diagnoseWithDate}.
 */
public final class DiagnosisReplayService {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisReplayService.class);
    private static final int FORWARD_DAYS = 5;

    private final DiagnosisGraph diagnosisGraph;
    private final KLineStore klineStore;
    private final FundamentalsClient fundClient;
    private final NewsClient newsClient;
    private final FundamentalsStore finDataStore;
    private final NewsCache newsCache;

    @Inject
    public DiagnosisReplayService(DiagnosisGraph diagnosisGraph, KLineStore klineStore,
                           FundamentalsClient fundClient, NewsClient newsClient,
                           FundamentalsStore finDataStore, NewsCache newsCache) {
        this.diagnosisGraph = diagnosisGraph;
        this.klineStore = klineStore;
        this.fundClient = fundClient;
        this.newsClient = newsClient;
        this.finDataStore = finDataStore;
        this.newsCache = newsCache;
    }

    public record BacktestResult(
        LocalDate date, Decision decision, int confidence, int position,
        BigDecimal entryPrice, BigDecimal exitPrice, BigDecimal returnPct, boolean win
    ) {}

    public record BacktestStats(
        int totalRuns, int wins, int losses, double winRate,
        double avgReturn, double avgWinReturn, double avgLossReturn,
        List<BacktestResult> results
    ) {}

    /** StockIdentity 重载。 */
    public BacktestStats run(StockIdentity stock, LocalDate from, LocalDate to) {
        return run(stock.code(), stock.market(), from, to);
    }

    public BacktestStats run(String code, Market market, LocalDate from, LocalDate to) {
        try {
            var fi = fundClient.fetch(StockIdentity.of(code, market));
            if (!fi.isEmpty()) finDataStore.append(code, fi);
        } catch (Exception e) {
            LOG.warn("Backtest fundamentals cache seed failed for {}: {}", code, e.getMessage());
        }
        // Collect latest news to seed the cache (for subsequent backtest dates)
        try {
            var articles = newsClient.fetch(code, "", market);
            if (!articles.isEmpty()) {
                newsCache.append(code, articles, to);
                LOG.info("Backtest: seeded {} news articles for {}", articles.size(), code);
            }
        } catch (Exception e) {
            LOG.warn("Backtest news cache seed failed: {}", e.getMessage());
        }

        // Get all available K-line trading days in range + buffer
        var allBars = klineStore.query(code, market, from, to.plusDays(FORWARD_DAYS),
            com.jujin.harness.market.store.KLineStore.ADJUST_QFQ); // V2 显式口径
        if (allBars.isEmpty()) {
            LOG.warn("No K-line data for {} in range {}-{}", code, from, to);
            return new BacktestStats(0, 0, 0, 0, 0, 0, 0, List.of());
        }
        var priceIndex = new LinkedHashMap<LocalDate, KLineBar>();
        for (var bar : allBars) priceIndex.put(bar.date(), bar);
        var tradingDays = new ArrayList<>(priceIndex.keySet());

        List<BacktestResult> results = new ArrayList<>();
        int total = 0, wins = 0, losses = 0;
        double sumReturn = 0, sumWin = 0, sumLoss = 0;

        for (int i = 0; i < tradingDays.size(); i++) {
            LocalDate date = tradingDays.get(i);
            if (date.isBefore(from) || date.isAfter(to)) continue;

            // 信号日 = date（diagnoseWithDate 用到 date 收盘数据）；入场 = **下一交易日
            // 开盘**（审计 2026-11-18 P1-2：收盘后才可得的信号不可能按同一收盘价成交，
            // 同 bar 收盘入场是 same-bar lookahead）。
            int entryIdx = i + 1;
            // Need enough future trading days for forward check（窗口自入场日起算）
            int fwdIdx = entryIdx + FORWARD_DAYS;
            if (fwdIdx >= tradingDays.size()) continue;

            var entryBar = priceIndex.get(tradingDays.get(entryIdx));
            var exitBar = priceIndex.get(tradingDays.get(fwdIdx));
            if (entryBar == null || exitBar == null) continue;

            // Run diagnosis as-of this date
            DiagnosisResult signal;
            try {
                signal = diagnosisGraph.diagnoseWithDate(code, market, date);
            } catch (Exception e) {
                LOG.warn("Backtest failed for {} on {}: {}", code, date, e.getMessage());
                continue;
            }
            Decision dec = signal.decision();

            // Forward return（次日开盘入场 → FORWARD_DAYS 后收盘；毛收益口径——
            // 未计费用/滑点/涨跌停，本指标定位是"信号命中率"而非可交易收益）
            BigDecimal entry = entryBar.open();
            BigDecimal exit = exitBar.close();
            BigDecimal ret = exit.subtract(entry).divide(entry, 4, RoundingMode.HALF_UP);

            boolean win;
            if (dec == Decision.BUY || dec == Decision.OVERWEIGHT) {
                win = ret.signum() > 0;
            } else if (dec == Decision.SELL || dec == Decision.UNDERWEIGHT) {
                win = ret.signum() < 0;
            } else {
                win = ret.signum() >= 0; // HOLD — price didn't fall
            }

            total++;
            if (win) { wins++; sumWin += ret.doubleValue(); }
            else { losses++; sumLoss += ret.doubleValue(); }
            sumReturn += ret.doubleValue();

            results.add(new BacktestResult(date, dec,
                signal.confidence() != null ? signal.confidence().intValue() : 0,
                signal.position() != null ? signal.position().intValue() : 0,
                entry, exit, ret.multiply(BigDecimal.valueOf(100)), win));
        }

        return new BacktestStats(total, wins, losses,
            total > 0 ? (double) wins / total : 0,
            total > 0 ? sumReturn / total : 0,
            wins > 0 ? sumWin / wins : 0,
            losses > 0 ? sumLoss / losses : 0,
            results);
    }
}
