package com.jujin.agent.analysis;

import com.jujin.agent.analysis.DiagnosisResult.Decision;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Named;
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
 * Virtual portfolio — records trades from diagnosis decisions, tracks P&L.
 */
public final class PortfolioService {

    private static final Logger LOG = LoggerFactory.getLogger(PortfolioService.class);
    private static final BigDecimal INITIAL_CASH = new BigDecimal("1000000");

    private final Path file;
    private final List<Trade> trades = new ArrayList<>();
    private BigDecimal cash = INITIAL_CASH;

    public record Trade(String date, String code, String name, Decision decision,
                        int position, BigDecimal price, int shares, String reason) {}

    public record PortfolioState(BigDecimal cash, List<Trade> trades, BigDecimal totalValue,
                                  BigDecimal pnl, double pnlPct) {}

    public PortfolioService(@Named("appDir") Path baseDir) {
        this.file = baseDir.resolve("portfolio.json");
        load();
    }

    /** Execute a diagnosis result as a trade. */
    public Trade execute(DiagnosisResult result, BigDecimal currentPrice) {
        if (result == null || currentPrice == null) return null;

        int positionPct = result.position() != null ? result.position().intValue() : 0;
        Decision dec = result.decision();
        if (dec == Decision.HOLD || positionPct == 0) return null;

        BigDecimal allocation = cash.multiply(BigDecimal.valueOf(positionPct))
            .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        int shares = allocation.divide(currentPrice, 0, RoundingMode.HALF_UP).intValue();
        if (shares == 0) return null;

        if (dec == Decision.BUY || dec == Decision.OVERWEIGHT) {
            BigDecimal cost = currentPrice.multiply(BigDecimal.valueOf(shares));
            cash = cash.subtract(cost);
        } else if (dec == Decision.SELL || dec == Decision.UNDERWEIGHT) {
            BigDecimal proceeds = currentPrice.multiply(BigDecimal.valueOf(shares));
            cash = cash.add(proceeds);
        }

        var trade = new Trade(result.date(), result.ticker(), result.tickerName(),
            dec, positionPct, currentPrice, shares, result.reasoning());
        trades.add(trade);
        save();
        LOG.info("Portfolio trade: {} {} {} {}股 @{} 现金余额={}",
            dec, result.ticker(), shares, currentPrice, cash.setScale(0, RoundingMode.HALF_UP));
        return trade;
    }

    public PortfolioState state() {
        return new PortfolioState(cash, List.copyOf(trades),
            cash, BigDecimal.ZERO, 0); // totalValue simplified: assume cash-only for now
    }

    // ── Persistence ──────────────────────────────────────

    private void load() {
        if (!Files.exists(file)) return;
        try {
            String json = Files.readString(file);
            JsonObject obj = JsonUtils.parseObject(json);
            cash = new BigDecimal(obj.getString("cash"));
            JsonArray arr = obj.getArray("trades");
            for (int i = 0; i < arr.size(); i++) {
                JsonObject t = arr.getObject(i);
                trades.add(new Trade(
                    t.getString("date"), t.getString("code"), t.getString("name"),
                    Decision.valueOf(t.getString("decision")),
                    t.getInt("position"), new BigDecimal(t.getString("price")),
                    t.getInt("shares"), t.getString("reason")));
            }
        } catch (Exception e) { LOG.warn("Failed to load portfolio", e); }
    }

    private void save() {
        try {
            var m = new LinkedHashMap<String, Object>();
            m.put("cash", cash.toString());
            var arr = new ArrayList<Map<String, Object>>();
            for (var t : trades) {
                arr.add(Map.of("date", t.date(), "code", t.code(), "name", t.name(),
                    "decision", t.decision().name(), "position", t.position(),
                    "price", t.price().toString(), "shares", t.shares(),
                    "reason", t.reason() != null && t.reason().length() > 100
                        ? t.reason().substring(0, 100) : t.reason()));
            }
            m.put("trades", arr);
            Files.writeString(file, JsonUtils.stringify(m));
        } catch (IOException e) { LOG.warn("Failed to save portfolio", e); }
    }
}
