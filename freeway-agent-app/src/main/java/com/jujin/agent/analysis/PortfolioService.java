package com.jujin.agent.analysis;

import com.jujin.agent.analyst.DiagnosisResult;
import com.jujin.agent.analyst.DiagnosisResult.Decision;
import com.jujin.agent.data.Market;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Virtual portfolio with A-share transaction cost model.
 *
 * <p>Fees (A-shares):<ul>
 * <li>印花税 0.05% (sell only)
 * <li>佣金 0.025% (both sides, min 5元)
 * <li>过户费 0.001% (both sides)
 * </ul>
 * US/HK: no stamp duty, commission $0 (most brokers).
 */
public final class PortfolioService {

    private static final Logger LOG = LoggerFactory.getLogger(PortfolioService.class);
    private static final BigDecimal INITIAL_CASH = new BigDecimal("1000000");

    private static final BigDecimal STAMP_DUTY = new BigDecimal("0.0005");   // 0.05% sell only
    private static final BigDecimal COMMISSION = new BigDecimal("0.00025");  // 0.025%
    private static final BigDecimal MIN_COMMISSION = new BigDecimal("5");    // min 5元
    private static final BigDecimal TRANSFER_FEE = new BigDecimal("0.00001"); // 0.001%

    private final Path file;
    private final List<Trade> trades = new ArrayList<>();
    private final Map<String, List<Holding>> holdings = new LinkedHashMap<>();
    private BigDecimal cash = INITIAL_CASH;

    public record Trade(String date, String code, String name, Decision decision,
                        int position, BigDecimal price, int shares,
                        BigDecimal fee, String reason) {}

    public record Holding(String code, String name, int shares, BigDecimal costBasis) {}

    public record PortfolioState(BigDecimal cash, List<Trade> trades, List<Holding> holdings,
                                  BigDecimal totalValue, BigDecimal pnl, double pnlPct) {}

    public PortfolioService(@Inject("appDir") Path baseDir) {
        this.file = baseDir.resolve("portfolio.json");
        load();
    }

    /** Execute a diagnosis result as a trade. */
    public Trade execute(DiagnosisResult result, BigDecimal currentPrice, Market market) {
        if (result == null || currentPrice == null) return null;

        int positionPct = result.position() != null ? result.position().intValue() : 0;
        Decision dec = result.decision();
        if (dec == Decision.HOLD || positionPct == 0) return null;

        BigDecimal alloc = cash.multiply(BigDecimal.valueOf(positionPct))
            .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        int shares = alloc.divide(currentPrice, 0, RoundingMode.HALF_UP).intValue();
        if (shares == 0) return null;

        BigDecimal fee = computeFee(currentPrice, shares, dec, market);
        Trade trade;

        if (dec == Decision.BUY || dec == Decision.OVERWEIGHT) {
            BigDecimal cost = currentPrice.multiply(BigDecimal.valueOf(shares)).add(fee);
            cash = cash.subtract(cost);
            holdings.computeIfAbsent(result.ticker(), k -> new ArrayList<>())
                .add(new Holding(result.ticker(), result.tickerName(), shares, currentPrice));
            trade = new Trade(result.date(), result.ticker(), result.tickerName(),
                dec, positionPct, currentPrice, shares, fee, result.reasoning());
        } else {
            var h = holdings.get(result.ticker());
            if (h == null || h.isEmpty()) return null;
            int sellable = h.stream().mapToInt(Holding::shares).sum();
            int toSell = Math.min(shares, sellable);
            if (toSell == 0) return null;
            BigDecimal proceeds = currentPrice.multiply(BigDecimal.valueOf(toSell)).subtract(fee);
            cash = cash.add(proceeds);
            // Reduce holdings (FIFO)
            int remaining = toSell;
            var it = h.iterator();
            while (it.hasNext() && remaining > 0) {
                var lot = it.next();
                if (lot.shares() <= remaining) {
                    remaining -= lot.shares();
                    it.remove();
                } else {
                    h.set(0, new Holding(lot.code(), lot.name(), lot.shares() - remaining, lot.costBasis()));
                    remaining = 0;
                }
            }
            if (h.isEmpty()) holdings.remove(result.ticker());
            trade = new Trade(result.date(), result.ticker(), result.tickerName(),
                dec, positionPct, currentPrice, toSell, fee, result.reasoning());
        }

        trades.add(trade);
        save();
        LOG.info("Portfolio {}: {} {} {}股 @{} 费用={} 余额={}",
            dec, result.ticker(), trade.shares(), currentPrice, fee, cash.setScale(0, RoundingMode.HALF_UP));
        return trade;
    }

    public PortfolioState state() {
        BigDecimal holdingsValue = BigDecimal.ZERO;
        for (var entry : holdings.entrySet()) {
            int totalShares = entry.getValue().stream().mapToInt(Holding::shares).sum();
            // Use latest cost basis for approximate valuation
            BigDecimal avgCost = entry.getValue().stream()
                    .map(Holding::costBasis).reduce(BigDecimal.ZERO, BigDecimal::add)
                    .divide(BigDecimal.valueOf(entry.getValue().size()), 2, RoundingMode.HALF_UP);
            holdingsValue = holdingsValue.add(avgCost.multiply(BigDecimal.valueOf(totalShares)));
        }
        BigDecimal totalValue = cash.add(holdingsValue);
        BigDecimal pnl = totalValue.subtract(INITIAL_CASH);
        double pnlPct = INITIAL_CASH.signum() != 0
            ? pnl.divide(INITIAL_CASH, 4, RoundingMode.HALF_UP).doubleValue() * 100 : 0;
        return new PortfolioState(cash, List.copyOf(trades), flattenHoldings(),
            totalValue, pnl, pnlPct);
    }

    // ── Fees ─────────────────────────────────────────────

    private BigDecimal computeFee(BigDecimal price, int shares, Decision dec, Market market) {
        if (market == Market.US) return BigDecimal.ZERO; // most US brokers $0
        BigDecimal amount = price.multiply(BigDecimal.valueOf(shares));
        BigDecimal commission = amount.multiply(COMMISSION).setScale(2, RoundingMode.HALF_UP);
        if (commission.compareTo(MIN_COMMISSION) < 0) commission = MIN_COMMISSION;
        BigDecimal transfer = amount.multiply(TRANSFER_FEE).setScale(2, RoundingMode.HALF_UP);
        BigDecimal stamp = (dec == Decision.SELL || dec == Decision.UNDERWEIGHT)
            ? amount.multiply(STAMP_DUTY).setScale(2, RoundingMode.HALF_UP)
            : BigDecimal.ZERO;
        return commission.add(transfer).add(stamp);
    }

    private List<Holding> flattenHoldings() {
        var result = new ArrayList<Holding>();
        for (var entry : holdings.entrySet())
            for (var h : entry.getValue())
                result.add(h);
        return result;
    }

    // ── Persistence ──────────────────────────────────────

    private void load() {
        if (!Files.exists(file)) return;
        try {
            String json = Files.readString(file);
            JsonObject obj = JsonUtils.parseObject(json);
            cash = new BigDecimal(obj.getString("cash"));
            JsonArray arr = obj.getArray("trades");
            if (arr != null) for (int i = 0; i < arr.size(); i++) {
                JsonObject t = arr.getObject(i);
                trades.add(new Trade(t.getString("date"), t.getString("code"), t.getString("name"),
                    Decision.valueOf(t.getString("decision")),
                    t.getInt("position"), new BigDecimal(t.getString("price")),
                    t.getInt("shares"), new BigDecimal(t.getString("fee")), t.getString("reason")));
            }
            JsonArray hArr = obj.getArray("holdings");
            if (hArr != null) for (int i = 0; i < hArr.size(); i++) {
                JsonObject h = hArr.getObject(i);
                String code = h.getString("code");
                holdings.computeIfAbsent(code, k -> new ArrayList<>())
                    .add(new Holding(code, h.getString("name"),
                        h.getInt("shares"), new BigDecimal(h.getString("costBasis"))));
            }
        } catch (Exception e) { LOG.warn("Failed to load portfolio", e); }
    }

    private void save() {
        try {
            var m = new LinkedHashMap<String, Object>();
            m.put("cash", cash.toString());
            m.put("trades", trades.stream().map(t -> Map.of(
                "date", t.date(), "code", t.code(), "name", t.name(),
                "decision", t.decision().name(), "position", t.position(),
                "price", t.price().toString(), "shares", t.shares(),
                "fee", t.fee().toString(), "reason", t.reason())).toList());
            m.put("holdings", flattenHoldings().stream().map(h -> Map.of(
                "code", h.code(), "name", h.name(), "shares", h.shares(),
                "costBasis", h.costBasis().toString())).toList());
            Files.writeString(file, JsonUtils.stringify(m));
        } catch (IOException e) { LOG.warn("Failed to save portfolio", e); }
    }
}
