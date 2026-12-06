import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.engine.BacktestEngine;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.strategy.SectorHeatService;
import com.jujin.harness.strategy.adapter.KLineMarketDataAccess;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

public class BenchmarkReplay {
    private static final LocalDate MONDAY = LocalDate.of(2025, 3, 10);
    private static final String BENCHMARK = "SH000905";

    private record Bar(LocalDate date, BigDecimal close) implements KLineBar {
        Bar(LocalDate date, int close) { this(date, BigDecimal.valueOf(close)); }
        public BigDecimal open() { return close; }
        public BigDecimal low() { return close; }
        public BigDecimal high() { return close; }
        public long volume() { return 100; }
    }

    private static void benchmarkWithRows(boolean includeFriday, boolean includeTuesday) {
        var store = new IndexKLineStore();
        if (includeFriday) store.rows.add(new Bar(MONDAY.minusDays(3), 100));
        store.rows.add(new Bar(MONDAY, 110));
        if (includeTuesday) store.rows.add(new Bar(MONDAY.plusDays(1), 110));
        var adapter = new KLineMarketDataAccess(null, store, new StockInfoIndex(),
            new SectorHeatService(), BENCHMARK);
        var prev = adapter.benchmarkClose(BENCHMARK, MONDAY.minusDays(1));
        store.reads = 0;
        var config = new BacktestConfig(MONDAY, MONDAY, 10_000, BENCHMARK, 0);
        var portfolio = new BacktestPortfolio(10_000, 1, 0);
        String outcome;
        try {
            var result = new BacktestEngine().runPipelined(config,
                (date, market, holdings, cash) -> List.of(), adapter, portfolio, null);
            var benchmarkNav = result.records().getFirst().benchmarkNav();
            if (!includeFriday || Math.abs(benchmarkNav - 1.10) > 1e-9) {
                throw new IllegalStateException("Unexpected Friday-to-Monday benchmark return");
            }
            outcome = String.format(Locale.ROOT, "benchmark NAV %.2f", benchmarkNav);
        } catch (IllegalStateException ex) {
            if ((includeFriday && includeTuesday)
                    || !ex.getMessage().contains("Benchmark data unavailable")) throw ex;
            outcome = "missing-benchmark error";
        }
        System.out.printf(Locale.ROOT,
            "B6 Friday row=%s, Tuesday row=%s, Sunday quote=%s, Monday outcome=%s, index range reads=%d%n",
            includeFriday, includeTuesday, prev, outcome, store.reads);
    }

    public static void main(String[] args) {
        benchmarkWithRows(true, false);
        benchmarkWithRows(true, true);
        benchmarkWithRows(false, true);
    }
}
