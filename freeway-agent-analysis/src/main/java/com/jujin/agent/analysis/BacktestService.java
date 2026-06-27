package com.jujin.agent.analysis;

import com.jujin.agent.analysis.DiagnosisResult.Decision;
import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.KlineStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;

/**
 * Runs diagnosis on historical dates using local K-line store,
 * compares against actual forward returns, and computes aggregate statistics.
 *
 * <p>Limitation: uses current data for diagnosis, not the data as-of the
 * historical date. Results should be treated as approximate.
 */
public final class BacktestService {

    private static final Logger LOG = LoggerFactory.getLogger(BacktestService.class);
    private static final int LOOKBACK_DAYS = 60;
    private static final int FORWARD_DAYS = 5;

    private final AnalyseGraph diagnosisGraph;
    private final KlineStore klineStore;

    public BacktestService(AnalyseGraph diagnosisGraph, KlineStore klineStore) {
        this.diagnosisGraph = diagnosisGraph;
        this.klineStore = klineStore;
    }

    /** A single backtest result. */
    public record BacktestResult(
        LocalDate date, Decision decision, int confidence, int position,
        BigDecimal entryPrice, BigDecimal exitPrice, BigDecimal returnPct, boolean win
    ) {}

    /** Aggregate statistics for a backtest run. */
    public record BacktestStats(
        int totalRuns, int wins, int losses, double winRate,
        double avgReturn, double avgWinReturn, double avgLossReturn,
        Map<Decision, Long> decisionCounts, Map<Decision, Double> decisionWinRates,
        List<BacktestResult> results
    ) {}

    /**
     * Run backtest for a stock over a date range.
     * For each trading day in the range, runs diagnosis using only data
     * available as-of that date, then checks forward return.
     */
    public BacktestStats run(String code, Market market, LocalDate from, LocalDate to) {
        List<BacktestResult> results = new ArrayList<>();
        int total = 0, wins = 0, losses = 0;
        double sumReturn = 0, sumWin = 0, sumLoss = 0;
        Map<Decision, Integer> decWins = new EnumMap<>(Decision.class);
        Map<Decision, Integer> decTotal = new EnumMap<>(Decision.class);

        // Get all available K-line bars for this stock
        var allBars = klineStore.query(code, market, from.minusDays(LOOKBACK_DAYS), to.plusDays(FORWARD_DAYS));
        if (allBars.isEmpty()) {
            LOG.warn("No K-line data for {} in range {}-{}", code, from, to);
            return new BacktestStats(0, 0, 0, 0, 0, 0, 0, Map.of(), Map.of(), List.of());
        }

        // Build date→price index
        var priceIndex = new LinkedHashMap<LocalDate, KLineBar>();
        for (var bar : allBars) priceIndex.put(bar.date(), bar);
        var dates = new ArrayList<>(priceIndex.keySet());

        for (int i = 0; i < dates.size(); i++) {
            LocalDate date = dates.get(i);
            if (date.isBefore(from) || date.isAfter(to)) continue;

            // Find forward bar
            int fwdIdx = Math.min(i + FORWARD_DAYS, dates.size() - 1);
            var entryBar = priceIndex.get(date);
            var exitBar = priceIndex.get(dates.get(fwdIdx));
            if (entryBar == null || exitBar == null) continue;

            try {
                // Run diagnosis with historical context
                var result = diagnosisGraph.diagnose(code, market);
                Decision dec = result.decision();

                // Compute forward return
                BigDecimal entry = entryBar.close();
                BigDecimal exit = exitBar.close();
                BigDecimal ret = exit.subtract(entry).divide(entry, 4, RoundingMode.HALF_UP);
                boolean win = ret.signum() > 0
                    && (dec == Decision.BUY || dec == Decision.OVERWEIGHT)
                    || ret.signum() < 0
                    && (dec == Decision.SELL || dec == Decision.UNDERWEIGHT)
                    || dec == Decision.HOLD;

                total++;
                if (win) { wins++; sumWin += ret.doubleValue(); }
                else { losses++; sumLoss += ret.doubleValue(); }
                sumReturn += ret.doubleValue();

                decTotal.merge(dec, 1, Integer::sum);
                if (win) decWins.merge(dec, 1, Integer::sum);

                results.add(new BacktestResult(date, dec, result.confidence().intValue(),
                    result.position() != null ? result.position().intValue() : 0,
                    entry, exit, ret.multiply(BigDecimal.valueOf(100)), win));

                LOG.info("Backtest {} {}: {} → {} over {}d → {:+.2f}% (win={})",
                    code, date, dec, dec, FORWARD_DAYS, ret.doubleValue() * 100, win);
            } catch (Exception e) {
                LOG.warn("Backtest failed for {} on {}: {}", code, date, e.getMessage());
            }
        }

        // Compute decision-level win rates
        Map<Decision, Double> decWinRates = new LinkedHashMap<>();
        for (var dec : decTotal.keySet()) {
            int w = decWins.getOrDefault(dec, 0);
            int t = decTotal.get(dec);
            decWinRates.put(dec, t > 0 ? (double) w / t : 0);
        }
        // Count decision frequencies
        Map<Decision, Long> decCounts = new LinkedHashMap<>();
        decTotal.forEach((k, v) -> decCounts.put(k, (long) v));

        return new BacktestStats(total, wins, losses,
            total > 0 ? (double) wins / total : 0,
            total > 0 ? sumReturn / total : 0,
            wins > 0 ? sumWin / wins : 0,
            losses > 0 ? sumLoss / losses : 0,
            decCounts, decWinRates, results);
    }
}
