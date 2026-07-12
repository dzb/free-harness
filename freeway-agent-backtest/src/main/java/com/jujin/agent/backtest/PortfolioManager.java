package com.jujin.agent.backtest;

import com.jujin.agent.backtest.trade.Order;
import com.jujin.agent.backtest.trade.Order.Enter;
import com.jujin.agent.backtest.trade.Order.Exit;
import com.jujin.agent.backtest.trade.Order.Adjust;
import com.jujin.agent.backtest.trade.AdjustType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;

/**
 * 组合管理器 — 持仓状态机。
 *
 * <p>职责：执行订单、扣除费用、T+1 验证、每日估值。
 * 不参与任何交易决策。
 */
public final class PortfolioManager {

    private static final Logger LOG = LoggerFactory.getLogger(PortfolioManager.class);

    private double cash;
    private final double singleMaxPct;   // 单票上限(1.0=无限制)
    private final double cashBufferPct;  // 现金缓冲(0.0=无缓冲)
    private final LinkedHashMap<String, Position> holdings = new LinkedHashMap<>();
    private final List<Order> todayOrders = new ArrayList<>();
    private double todayFees;

    /** 无仓位上限(兼容旧调用方, 单票100%/无缓冲 = 现状行为)。 */
    public PortfolioManager(double initialCapital) {
        this(initialCapital, 1.0, 0.0);
    }

    /** 带风控上限。 */
    public PortfolioManager(double initialCapital, double singleMaxPct, double cashBufferPct) {
        this.cash = initialCapital;
        this.singleMaxPct = singleMaxPct;
        this.cashBufferPct = cashBufferPct;
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /**
     * 执行当日全部订单(使用正常收盘价=现状行为)。
     * 等效于 {@link #apply(List, MarketSnapshot, BacktestConfig, Map)} 传入 null。
     */
    public void apply(List<Order> orders, MarketSnapshot snapshot, BacktestConfig config) {
        apply(orders, snapshot, config, null);
    }

    /**
     * 执行当日全部订单(支持填充价格覆盖)。
     *
     * @param orders     订单列表
     * @param snapshot   市场快照(含收盘价)
     * @param config     交易费用
     * @param fillPrices 填充价格覆盖(code→price), 无覆盖项用 snapshot.price()。null=全用收盘价
     */
    public void apply(List<Order> orders, MarketSnapshot snapshot, BacktestConfig config,
                       Map<String, Double> fillPrices) {
        todayOrders.clear();
        todayFees = 0;

        for (Order o : orders) {
            switch (o) {
                case Enter e -> applyEnter(e, snapshot, config, fillPrices);
                case Exit  x -> applyExit(x, snapshot, config, fillPrices);
                case Adjust a -> applyAdjust(a, snapshot, config, fillPrices);
                default -> {}
            }
        }
    }

    /** 按当日收盘价重估全部持仓。 */
    public void revalue(MarketSnapshot snapshot) {
        for (var pos : holdings.values()) {
            double price = snapshot.price(pos.code());
            boolean suspended = snapshot.isSuspended(pos.code());
            pos.markPrice(price > 0 ? price : pos.currentPrice(), suspended);
        }
    }

    /** 更新持仓的评分峰值记录。 */
    public void updateScores(Map<String, Double> scores) {
        for (var e : scores.entrySet()) {
            var pos = holdings.get(e.getKey());
            if (pos != null) pos.updatePeakScore(e.getValue());
        }
    }

    // ── 访问器 ──────────────────────────────────────

    public double nav() {
        double mv = 0;
        for (var pos : holdings.values()) mv += pos.marketValue();
        return cash + mv;
    }

    public double availableCash() { return cash; }

    public List<Position> positions() { return List.copyOf(holdings.values()); }

    public List<Order> executedToday() { return List.copyOf(todayOrders); }

    public double todayFees() { return todayFees; }

    public int positionCount() { return holdings.size(); }

    // ═══════════════════════════════════════════════════════════════
    // 涨跌停检测
    // ═══════════════════════════════════════════════════════════════

    /** 涨停 (±10% for A股主版, 近似) */
    private boolean isLimitUp(String code, double price, MarketSnapshot snapshot) {
        if (snapshot.fallback() == null) return false;
        var prev = snapshot.fallback().closingPrice(code, snapshot.market(), snapshot.date().minusDays(1));
        if (prev.isEmpty() || prev.getAsDouble() <= 0) return false;
        double limitPrice = Math.round(prev.getAsDouble() * 1.10 * 100) / 100.0;
        return price >= limitPrice - 0.001;
    }

    /** 跌停 */
    private boolean isLimitDown(String code, double price, MarketSnapshot snapshot) {
        if (snapshot.fallback() == null) return false;
        var prev = snapshot.fallback().closingPrice(code, snapshot.market(), snapshot.date().minusDays(1));
        if (prev.isEmpty() || prev.getAsDouble() <= 0) return false;
        double limitPrice = Math.round(prev.getAsDouble() * 0.90 * 100) / 100.0;
        return price <= limitPrice + 0.001;
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部 — 订单执行
    // ═══════════════════════════════════════════════════════════════

    /** 用匹配价格: 优先 fillPrices 覆盖, 否则用 snapshot.price(=收盘价)。 */
    private double priceFor(String code, MarketSnapshot snapshot, Map<String, Double> fillPrices) {
        if (fillPrices != null) {
            var p = fillPrices.get(code);
            if (p != null && p > 0) return p;
        }
        return snapshot.price(code);
    }

    /** 买入时计算单票上限+现金缓冲截断。返回最大可用投资额(含费用)。 */
    private double enforceCaps(double desiredInvest, double price) {
        double nav = nav();
        // 单票上限: 该票持仓市值不得超过 singleMaxPct × NAV
        double maxByPosition = singleMaxPct < 1.0 ? singleMaxPct * nav : Double.MAX_VALUE;
        // 现金缓冲: 交易后现金不得低于 cashBufferPct × NAV
        double maxByBuffer = cashBufferPct > 0 ? (availableCash() - cashBufferPct * nav) : Double.MAX_VALUE;
        double capped = Math.min(desiredInvest, Math.min(maxByPosition, maxByBuffer));
        if (capped < desiredInvest && capped > 0) {
            LOG.info(String.format("  仓位截断: 投入%.2f→%.2f (上限%.0f%% 缓冲%.0f%%)",
                desiredInvest, capped, singleMaxPct * 100, cashBufferPct * 100));
        }
        return Math.max(0, Math.min(capped, availableCash()));
    }

    private void applyEnter(Enter e, MarketSnapshot snapshot, BacktestConfig config,
                             Map<String, Double> fillPrices) {
        double price = priceFor(e.code(), snapshot, fillPrices);
        if (price <= 0 || snapshot.isSuspended(e.code())) {
            LOG.debug("  跳过买入 {}({}) — 停牌或无收盘价", e.code(), e.name());
            return;
        }
        if (isLimitUp(e.code(), price, snapshot)) {
            LOG.debug("  跳过买入 {}({}) — 涨停无法买入", e.code(), e.name());
            return;
        }

        int newPicks = (int)(e.shares() / (e.price() > 0 ? 1.0 : price)) + 1;
        double perStock = holdings.isEmpty() && newPicks > 0 ? availableCash() / newPicks : e.shares() * price;

        if (e.shares() > 0) {
            double invest = Math.min(e.shares() * price, enforceCaps(e.shares() * price, price));
            if (invest <= 0) return;
            double fee = invest * (config.commission() + config.slippage());
            invest -= fee;
            double shares = invest / price;
            if (shares <= 0) return;
            cash -= (invest + fee);
            todayFees += fee;
            cash += (e.shares() * price - invest - fee);
            if (cash < 0) cash = 0;
            var pos = new Position(e.code(), e.name(), "", shares, price,
                snapshot.date(), snapshot.date().plusDays(1), price);
            holdings.put(e.code(), pos);
            todayOrders.add(e);
            LOG.info(String.format("  买入 %s(%s) %.0f股 @%.2f 投入%.2f 费%.2f 剩现金%.2f [%s]",
                e.code(), e.name(), shares, price, invest, fee, cash, e.reason()));
        } else {
            double available = enforceCaps(availableCash(), price);
            double investPer = available / Math.max(newPicks, 1);
            double fee = investPer * (config.commission() + config.slippage());
            double invest = investPer - fee;
            if (invest <= 0) return;
            double shares = invest / price;
            cash -= investPer;
            todayFees += fee;
            var pos = new Position(e.code(), e.name(), "", shares, price,
                snapshot.date(), snapshot.date().plusDays(1), price);
            holdings.put(e.code(), pos);
            todayOrders.add(e);
            LOG.info(String.format("  买入 %s(%s) %.0f股 @%.2f 投入%.2f 费%.2f 剩现金%.2f [%s]",
                e.code(), e.name(), shares, price, invest, fee, cash, e.reason()));
        }
    }

    private void applyExit(Exit x, MarketSnapshot snapshot, BacktestConfig config,
                            Map<String, Double> fillPrices) {
        var pos = holdings.get(x.code());
        if (pos == null) return;

        // T+1 检查
        if (snapshot.date().isBefore(pos.availableDate())) {
            LOG.debug("  跳过卖出 {} — T+1未到 (可卖日 {})", x.code(), pos.availableDate());
            return;
        }

        double price = priceFor(x.code(), snapshot, fillPrices);
        if (price <= 0) {
            LOG.debug("  跳过卖出 {} — 停牌或无收盘价", x.code());
            return;
        }
        if (isLimitDown(x.code(), price, snapshot)) {
            LOG.debug("  跳过卖出 {} — 跌停无法卖出", x.code());
            return;
        }

        double proceeds = pos.shares() * price;
        double fee = proceeds * (config.stampTax() + config.commission() + config.slippage());
        double realizedRet = pos.avgCost() > 0 ? (price - pos.avgCost()) / pos.avgCost() : 0;
        cash += proceeds - fee;
        todayFees += fee;
        holdings.remove(x.code());
        todayOrders.add(x);
        LOG.info(String.format("  卖出 %s(%s) %.0f股 @%.2f 得%.2f 费%.2f 收益%.1f%% 剩现金%.2f [%s]",
            x.code(), pos.name(), pos.shares(), price, proceeds, fee, realizedRet * 100, cash, x.detail()));
    }

    private void applyAdjust(Adjust a, MarketSnapshot snapshot, BacktestConfig config,
                              Map<String, Double> fillPrices) {
        var pos = holdings.get(a.code());
        if (pos == null || snapshot.isSuspended(a.code())) return;

        double price = priceFor(a.code(), snapshot, fillPrices);
        if (price <= 0) return;

        if (a.type() == AdjustType.ADD) {
            double additionalInvest = pos.marketValue() * a.deltaRatio();
            double fee = additionalInvest * (config.commission() + config.slippage());
            additionalInvest -= fee;
            if (additionalInvest > availableCash()) additionalInvest = availableCash();
            if (additionalInvest <= 0) return;
            double newShares = additionalInvest / price;
            double newAvgCost = (pos.avgCost() * pos.shares() + price * newShares) / (pos.shares() + newShares);
            var updated = new Position(pos.code(), pos.name(), pos.strategyId(),
                pos.shares() + newShares, newAvgCost,
                pos.entryDate(), pos.availableDate(), price);
            holdings.put(pos.code(), updated);
            cash -= (additionalInvest + fee);
            todayFees += fee;
            todayOrders.add(a);
            LOG.info(String.format("  加仓 %s(%s) +%.0f股 @%.2f 追加%.2f 费%.2f 剩现金%.2f [%s]",
                pos.code(), pos.name(), newShares, price, additionalInvest, fee, cash, a.reason()));
        } else if (a.type() == AdjustType.REDUCE) {
            double reduceShares = pos.shares() * a.deltaRatio();
            if (reduceShares <= 0) return;
            double proceeds = reduceShares * price;
            double fee = proceeds * (config.stampTax() + config.commission() + config.slippage());
            cash += proceeds - fee;
            todayFees += fee;
            if (pos.shares() - reduceShares <= 0) {
                holdings.remove(pos.code());
            } else {
                var updated = new Position(pos.code(), pos.name(), pos.strategyId(),
                    pos.shares() - reduceShares, pos.avgCost(),
                    pos.entryDate(), pos.availableDate(), price);
                holdings.put(pos.code(), updated);
            }
            todayOrders.add(a);
            LOG.info(String.format("  减仓 %s(%s) -%.0f股 @%.2f 得%.2f 费%.2f 剩现金%.2f [%s]",
                pos.code(), pos.name(), reduceShares, price, proceeds, fee, cash, a.reason()));
        }
    }
}
