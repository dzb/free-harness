package com.jujin.harness.analysis;

import com.jujin.harness.diagnosis.DiagnosisResult.Decision;
import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.freeway.ioc.annotation.Inject;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Virtual portfolio with A-share transaction cost model — one portfolio per account.
 *
 * <p>Storage lives in {@link AccountStore} (SQLite): cash on the account row,
 * FIFO lots in portfolio_holdings, trades in portfolio_trades; each execute is one
 * transaction. The fee model and FIFO logic are unchanged from the JSON-file era.
 *
 * <p>Fees (A-shares):<ul>
 * <li>印花税 0.05% (sell only)
 * <li>佣金 0.025% (both sides, min 5元)
 * <li>过户费 0.001% (both sides)
 * </ul>
 */
public final class PortfolioService {

    private static final Logger LOG = LoggerFactory.getLogger(PortfolioService.class);
    private static final BigDecimal DEFAULT_INITIAL_CASH = new BigDecimal("1000000");

    private static final BigDecimal STAMP_DUTY = new BigDecimal("0.0005");   // 0.05% sell only
    private static final BigDecimal COMMISSION = new BigDecimal("0.00025");  // 0.025%
    private static final BigDecimal MIN_COMMISSION = new BigDecimal("5");    // min 5元
    private static final BigDecimal TRANSFER_FEE = new BigDecimal("0.00001"); // 0.001%

    private final AccountStore accounts;

    public record Trade(String date, String code, String name, Decision decision,
                        int position, BigDecimal price, int shares,
                        BigDecimal fee, String reason) {}

    public record Holding(String code, String name, int shares, BigDecimal costBasis) {}

    public record PortfolioState(BigDecimal cash, List<Trade> trades, List<Holding> holdings,
                                  BigDecimal totalValue, BigDecimal pnl, double pnlPct) {}

    public PortfolioService(@Inject AccountStore accounts) {
        this.accounts = accounts;
    }

    /** Execute a diagnosis result as a trade on the given account. */
    public Trade execute(String accountId, DiagnosisResult result, BigDecimal currentPrice, Market market) {
        if (result == null || currentPrice == null) return null;

        int positionPct = result.position() != null ? result.position().intValue() : 0;
        Decision dec = result.decision();
        if (dec == Decision.HOLD || positionPct == 0) return null;

        BigDecimal cash = accounts.cashOf(accountId);
        BigDecimal alloc = cash.multiply(BigDecimal.valueOf(positionPct))
            .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        int shares = alloc.divide(currentPrice, 0, RoundingMode.HALF_UP).intValue();
        if (shares == 0) return null;

        BigDecimal fee = computeFee(currentPrice, shares, dec);
        Trade trade;

        // Working copy of the affected code's lots (FIFO by id — AccountStore returns id-ordered)
        List<AccountStore.Lot> codeLots = new ArrayList<>(
            accounts.holdings(accountId).stream()
                .filter(l -> l.code().equals(result.ticker())).toList());
        List<AccountStore.Lot> others = accounts.holdings(accountId).stream()
            .filter(l -> !l.code().equals(result.ticker())).toList();
        BigDecimal newCash;

        if (dec == Decision.BUY || dec == Decision.OVERWEIGHT) {
            BigDecimal cost = currentPrice.multiply(BigDecimal.valueOf(shares)).add(fee);
            newCash = cash.subtract(cost);
            codeLots.add(new AccountStore.Lot(0, result.ticker(), result.tickerName(),
                shares, currentPrice));
            trade = new Trade(result.date(), result.ticker(), result.tickerName(),
                dec, positionPct, currentPrice, shares, fee, result.reasoning());
        } else {
            if (codeLots.isEmpty()) return null;
            int sellable = codeLots.stream().mapToInt(AccountStore.Lot::shares).sum();
            int toSell = Math.min(shares, sellable);
            if (toSell == 0) return null;
            BigDecimal proceeds = currentPrice.multiply(BigDecimal.valueOf(toSell)).subtract(fee);
            newCash = cash.add(proceeds);
            // Reduce holdings (FIFO)
            int remaining = toSell;
            var it = codeLots.iterator();
            while (it.hasNext() && remaining > 0) {
                var lot = it.next();
                if (lot.shares() <= remaining) {
                    remaining -= lot.shares();
                    it.remove();
                } else {
                    codeLots.set(0, new AccountStore.Lot(lot.id(), lot.code(), lot.name(),
                        lot.shares() - remaining, lot.costBasis()));
                    remaining = 0;
                }
            }
            trade = new Trade(result.date(), result.ticker(), result.tickerName(),
                dec, positionPct, currentPrice, toSell, fee, result.reasoning());
        }

        var allLotsAfter = new ArrayList<>(codeLots);
        allLotsAfter.addAll(others);
        accounts.recordTradeTx(accountId,
            new AccountStore.TradeRow(trade.date(), trade.code(), trade.name(),
                trade.decision().name(), trade.position(), trade.price(),
                trade.shares(), trade.fee(), trade.reason()),
            allLotsAfter, newCash);

        LOG.info("Portfolio[{}]: {} {} {}股 @{} 费用={} 余额={}",
            accountId, dec, result.ticker(), trade.shares(), currentPrice, fee,
            newCash.setScale(0, RoundingMode.HALF_UP));
        return trade;
    }

    /** Portfolio state for the account (latest {@code tradeLimit} trades). */
    public PortfolioState state(String accountId, int tradeLimit) {
        BigDecimal initial = accounts.account(accountId).initialCash();
        BigDecimal cash = accounts.cashOf(accountId);
        BigDecimal holdingsValue = BigDecimal.ZERO;
        var byCode = new java.util.LinkedHashMap<String, List<AccountStore.Lot>>();
        for (AccountStore.Lot lot : accounts.holdings(accountId))
            byCode.computeIfAbsent(lot.code(), k -> new ArrayList<>()).add(lot);

        var flat = new ArrayList<Holding>();
        for (var entry : byCode.entrySet()) {
            int totalShares = entry.getValue().stream().mapToInt(AccountStore.Lot::shares).sum();
            // Use average cost basis for approximate valuation
            BigDecimal avgCost = entry.getValue().stream()
                    .map(AccountStore.Lot::costBasis).reduce(BigDecimal.ZERO, BigDecimal::add)
                    .divide(BigDecimal.valueOf(entry.getValue().size()), 2, RoundingMode.HALF_UP);
            holdingsValue = holdingsValue.add(avgCost.multiply(BigDecimal.valueOf(totalShares)));
            AccountStore.Lot first = entry.getValue().get(0);
            flat.add(new Holding(entry.getKey(), first.name(), totalShares, avgCost));
        }
        BigDecimal totalValue = cash.add(holdingsValue);
        BigDecimal pnl = totalValue.subtract(initial);
        double pnlPct = initial.signum() != 0
            ? pnl.divide(initial, 4, RoundingMode.HALF_UP).doubleValue() * 100 : 0;

        List<Trade> trades = accounts.trades(accountId, tradeLimit).stream()
            .map(t -> new Trade(t.date(), t.code(), t.name(),
                Decision.valueOf(t.decision()), t.position(), t.price(),
                t.shares(), t.fee(), t.reason()))
            .toList();
        return new PortfolioState(cash, trades, flat, totalValue, pnl, pnlPct);
    }

    // ── Fees ─────────────────────────────────────────────

    private BigDecimal computeFee(BigDecimal price, int shares, Decision dec) {
        BigDecimal amount = price.multiply(BigDecimal.valueOf(shares));
        BigDecimal commission = amount.multiply(COMMISSION).setScale(2, RoundingMode.HALF_UP);
        if (commission.compareTo(MIN_COMMISSION) < 0) commission = MIN_COMMISSION;
        BigDecimal transfer = amount.multiply(TRANSFER_FEE).setScale(2, RoundingMode.HALF_UP);
        BigDecimal stamp = (dec == Decision.SELL || dec == Decision.UNDERWEIGHT)
            ? amount.multiply(STAMP_DUTY).setScale(2, RoundingMode.HALF_UP)
            : BigDecimal.ZERO;
        return commission.add(transfer).add(stamp);
    }
}
