package com.jujin.agent.cli.dto;

import java.util.List;

/** Typed DTOs for CLI API responses. Replaces manual extractStr/extractArray. */
public final class ApiResponses {

    public record BacktestMetrics(double totalReturn, double annualizedReturn, double benchmarkReturn,
            double alpha, double sharpe, double sortino, double maxDrawdown, double calmar,
            double winRate, int totalPeriods, int totalTrades) {}

    public record BacktestConfig(String startDate, String endDate, double initialCapital,
            double stampTax, double commission, double slippage, String benchmarkCode) {}

    public record BacktestResult(String strategyId, BacktestMetrics metrics, BacktestConfig config) {}

    public record CollectResult(int collected, int watchlist, int sectors, int fundamentals) {}

    public record QuoteInfo(String code, String name, String price, String changePct,
            String pe, String pb, String marketCap) {}

    public record WatchlistStock(String code, String name, String price, String changePct,
            String pe, String lastDecision) {}

    public record WatchlistOverview(String cash, String pnl, String pnlPct,
            List<WatchlistStock> stocks) {}

    public record BatchStock(String code, String name, double score, String signal,
            double techScore, double fundamentalScore, String reason) {}

    public record BatchRecommendation(String date, String status,
            List<BatchStock> overall, List<StrategyPicks> strategies) {}

    public record StrategyPicks(String strategy, List<BatchStock> picks) {}

    public record SearchResult(int count, List<SearchItem> results) {}

    public record SearchItem(String code, String name, String market) {}

    public record FreshnessInfo(String code, String today, String latestKLine, boolean fresh) {}

    public record CalibrateResult(String strategy, double sharpe, double sortino,
            double maxDrawdown, double winRate, double calmarScore, double[] weights) {}
}
