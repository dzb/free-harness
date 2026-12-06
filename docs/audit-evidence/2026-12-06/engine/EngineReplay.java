import com.jujin.freeway.ioc.event.EventBus;
import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.engine.BacktestEngine;
import com.jujin.harness.backtest.engine.BacktestResult;
import com.jujin.harness.backtest.engine.SignalProvider;
import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.portfolio.BacktestPortfolio;
import com.jujin.harness.market.Market;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalDouble;

public class EngineReplay {
    private static final LocalDate START = LocalDate.of(2025, 3, 3);
    private static final String STOCK = "600001";
    private static final double CAPITAL = 10_000;

    // Unspecified future days stay flat. Missing an opening quote never removes the close.
    private record Quotes(double[] prices, LocalDate missingOpen) implements MarketDataAccess {
        double price(LocalDate date) {
            int index = (int) ChronoUnit.DAYS.between(START, date);
            return prices[Math.clamp(index, 0, prices.length - 1)];
        }

        public OptionalDouble closingPrice(String code, Market market, LocalDate date) {
            return OptionalDouble.of(price(date));
        }

        public OptionalDouble openPrice(String code, Market market, LocalDate date) {
            return date.equals(missingOpen) ? OptionalDouble.empty() : OptionalDouble.of(price(date));
        }

        public OptionalDouble lastAvailablePrice(String code, Market market, LocalDate date, int days) {
            return closingPrice(code, market, date.minusDays(1));
        }

        public OptionalDouble benchmarkClose(String index, LocalDate date) {
            return OptionalDouble.of(100);
        }

        public MarketSnapshot snapshot(LocalDate date, Market market) {
            return new MarketSnapshot(date, market, Map.of(STOCK, price(date)),
                Map.of(), Map.of(), 0, 0, 50, 0, 1, this, null);
        }
    }

    private static BacktestResult run(double[] prices, int lots, LocalDate end, EventBus bus) {
        return run(new Quotes(prices, null), lots, end, bus);
    }

    private static BacktestResult run(Quotes quotes, int lots, LocalDate end, EventBus bus) {
        return run(quotes, lots, end, bus, new DefaultBroker(0, 0, 0));
    }

    private static BacktestResult run(Quotes quotes, int lots, LocalDate end, EventBus bus,
                                      DefaultBroker broker) {
        var config = new BacktestConfig(START, end, CAPITAL, "SH000905", 0);
        var limits = new BacktestPortfolio.PyramidParams(1, 10, 5, 0, 0, 1, .10, .30, 0);
        var portfolio = new BacktestPortfolio(CAPITAL, 1, 0, false, broker, limits);
        SignalProvider signal = (date, market, holdings, cash) -> {
            if (!date.equals(START)) return List.of();
            double price = market.price(STOCK);
            return List.of(new Order.Enter(STOCK, "sample", price * lots * 100, price,
                "audit", 0, lots));
        };
        return new BacktestEngine().runPipelined(config, signal, quotes, portfolio, bus);
    }

    private static void splitScenario() {
        var end = START.plusDays(2);
        var flat = run(new double[]{10, 10, 10}, 10, end, null).records().getLast();
        if (flat.nav() != CAPITAL) throw new IllegalStateException("Flat-price control failed.");
        // Hypothesis: 2-for-1 share expansion fully explains the raw price drop.
        // The baseline engine has no input for crediting that event to this holder.
        var split = run(new double[]{10, 10, 5}, 10, end, null).records().getLast();
        System.out.printf("B1 flat=%.2f, split end NAV=%.2f, shares=%.0f%n",
            flat.nav(), split.nav(), split.positions().getFirst().shares());
    }

    private static void stoppedRuns() {
        double[] prices = new double[15];
        double quote = 10;
        for (int i = 0; i < prices.length; i++) {
            if (i >= 2 && START.plusDays(i).getDayOfWeek().getValue() <= 5) {
                quote = Math.round(quote * .91 * 100) / 100.0;
            }
            prices[i] = quote;
        }
        for (var requestedEnd : List.of(START.plusDays(28), START.plusDays(364))) {
            var result = run(prices, 10, requestedEnd, new EventBus());
            var last = result.records().getLast();
            System.out.printf("B2 requested=%s, actual=%s, NAV=%.2f, return=%.2f%%, annual=%.2f%%%n",
                requestedEnd, last.date(), last.nav(), result.metrics().totalReturn() * 100,
                result.metrics().annualizedReturn() * 100);
        }
        var detached = run(prices, 10, START.plusDays(28), null);
        System.out.printf("B2 same path without bus: actual=%s%n", detached.records().getLast().date());
    }

    private static void fillRecord() {
        // Equal signal and execution prices reconcile; at the main-board limit-up
        // the synthetic order has no fill and must not be treated as one.
        var flat = run(new double[]{10, 10}, 1, START.plusDays(1), null).records().getLast();
        var limit = run(new double[]{10, 11}, 1, START.plusDays(1), null).records().getLast();
        if (flat.cash() != 9_000 || flat.positions().getFirst().avgCost() != 10
                || limit.cash() != CAPITAL || !limit.positions().isEmpty()) {
            throw new IllegalStateException("Flat or limit-up control failed.");
        }
        System.out.printf("B3 equal quotes cash=%.2f, limit-up cash=%.2f positions=%d%n",
            flat.cash(), limit.cash(), limit.positions().size());
        var result = run(new double[]{10, 10.5}, 1, START.plusDays(1), null);
        var last = result.records().getLast();
        System.out.printf("B3 cash=%.2f, actual cost=%.2f, recorded orders=%s%n",
            last.cash(), last.positions().getFirst().avgCost(), last.toJson(CAPITAL).get("orders"));
        var standard = run(new Quotes(new double[]{10, 10.5}, null), 1,
            START.plusDays(1), null, DefaultBroker.standard()).records().getLast();
        System.out.printf("B3 standard broker cash=%.4f, day fee=%.4f, JSON fee=%s, orders=%s%n",
            standard.cash(), standard.fees(), standard.toJson(CAPITAL).get("fees"),
            standard.toJson(CAPITAL).get("orders"));
    }

    private static void trailingReduction() {
        // Buy on Mar 4. Reach 14 on Mar 11, then decline over two sessions to
        // 12.50 on Mar 13, beyond a 10% trailing threshold without a limit-down.
        double[] prices = {10, 10, 10.8, 11.7, 12.7, 12.7, 12.7, 13.8, 14, 13.3,
            12.5, 12.45, 12.45, 12.45, 12.45};
        var end = START.plusDays(14);
        var missedDate = START.plusDays(11);
        var normal = run(new Quotes(prices, null), 2, end, null);
        var missed = run(new Quotes(prices, missedDate), 2, end, null);
        double intact = normal.records().stream().filter(r -> r.date().isBefore(missedDate))
            .toList().getLast().positions().getFirst().shares();
        double normalShares = normal.records().getLast().positions().getFirst().shares();
        double missedShares = missed.records().getLast().positions().getFirst().shares();
        if (intact != 200 || normalShares != 100) {
            throw new IllegalStateException("Valid-open trailing-reduction control failed.");
        }
        System.out.printf("B4 prior=%.0f, valid open %s -> %.0f, missing open -> %.0f as of %s%n",
            intact, missedDate, normalShares, missedShares, end);
    }

    public static void main(String[] args) {
        Locale.setDefault(Locale.ROOT);
        splitScenario();
        stoppedRuns();
        fillRecord();
        trailingReduction();
    }
}
