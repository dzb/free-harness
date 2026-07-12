package com.jujin.agent.analyst;

import com.jujin.agent.analyst.DiagnosisResult.Decision;
import com.jujin.agent.data.FundamentalsClient;
import com.jujin.agent.data.StockIdentity;
import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.NewsClient;
import com.jujin.agent.data.db.FundamentalsCache;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.db.NewsCache;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Runs diagnosis as-of each historical date, using only data available
 * up to that point. Requires {@link AnalyseGraph#diagnoseWithDate}.
 */
public final class DiagnosisReplayService {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisReplayService.class);
    private static final int LOOKBACK_DAYS = 60;
    private static final int FORWARD_DAYS = 5;

    private final AnalyseGraph diagnosisGraph;
    private final KlineStore klineStore;
    private final FundamentalsClient fundClient;
    private final NewsClient newsClient;
    private final FundamentalsCache fundamentalsCache;
    private final NewsCache newsCache;

    @Inject
    public DiagnosisReplayService(AnalyseGraph diagnosisGraph, KlineStore klineStore,
                           FundamentalsClient fundClient, NewsClient newsClient,
                           FundamentalsCache fundamentalsCache, NewsCache newsCache) {
        this.diagnosisGraph = diagnosisGraph;
        this.klineStore = klineStore;
        this.fundClient = fundClient;
        this.newsClient = newsClient;
        this.fundamentalsCache = fundamentalsCache;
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
        // Use IoC-injected caches (set via constructor or lazy init)
        // Caches are injected via constructor; fall back to direct creation for test compatibility
        var fundCache = this.fundamentalsCache != null ? this.fundamentalsCache
            : new FundamentalsCache(Path.of(System.getProperty("user.home"), ".freeway-agent"));
        var newsCacher = this.newsCache != null ? this.newsCache
            : new NewsCache(Path.of(System.getProperty("user.home"), ".freeway-agent"));
        try {
            var fi = fundClient.fetch(StockIdentity.of(code, market));
            if (!fi.isEmpty()) fundCache.append(code, fi);
        } catch (Exception e) {
            LOG.warn("Backtest fundamentals cache seed failed for {}: {}", code, e.getMessage());
        }
        // Collect latest news to seed the cache (for subsequent backtest dates)
        try {
            var articles = newsClient.fetch(code, "", market);
            if (!articles.isEmpty()) {
                newsCacher.append(code, articles, to);
                LOG.info("Backtest: seeded {} news articles for {}", articles.size(), code);
            }
        } catch (Exception e) {
            LOG.warn("Backtest news cache seed failed: {}", e.getMessage());
        }

        // Get all available K-line trading days in range + buffer
        var allBars = klineStore.query(code, market, from, to.plusDays(FORWARD_DAYS));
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

            // Need enough future trading days for forward check
            int fwdIdx = i + FORWARD_DAYS;
            if (fwdIdx >= tradingDays.size()) continue;

            var entryBar = priceIndex.get(date);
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

            // Forward return
            BigDecimal entry = entryBar.close();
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
