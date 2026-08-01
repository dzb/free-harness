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
    private final boolean contrarian;    // true=价值逆向(恐慌时加仓)
    private final Broker broker;         // 可插拔执行规则（涨跌停/费率）
    private final LinkedHashMap<String, Position> holdings = new LinkedHashMap<>();
    private final List<Order> todayOrders = new ArrayList<>();
    private double todayFees;

    /** 盈利交易计数（用于 tradeWinRate）。 */
    private int winningTrades;
    /** 总交易退出计数。 */
    private int totalExits;

    /** 本次 apply 批次的买入指令数 — 用于等额资金分配。 */
    private transient int pendingEnterCount;
    /** 处理完退出/调仓后、买入前的可用现金 — 等额分配基数。 */
    private transient double availableForEnters;

    /** 全参数: 初始资金 + 风控 + 逆向模式 + 可插拔 Broker。 */
    public PortfolioManager(double initialCapital, double singleMaxPct,
                             double cashBufferPct, boolean contrarian,
                             Broker broker) {
        this.cash = initialCapital;
        this.singleMaxPct = singleMaxPct;
        this.cashBufferPct = cashBufferPct;
        this.contrarian = contrarian;
        this.broker = broker != null ? broker : DefaultBroker.standard();
    }

    // Kelly table and halfKellyFactor removed — sizing now via Sizer interface

    /** 等额分配: 按 enterCount 等分现金，每只最高限额由 singleMaxPct 控制。 */
    static final boolean EQUAL_WEIGHT_ENABLED = true;

    /** 无仓位上限(兼容旧调用方, 单票100%/无缓冲 = 现状行为)。 */
    public PortfolioManager(double initialCapital) {
        this(initialCapital, 1.0, 0.0, false);
    }

    /** 带风控上限。 */
    public PortfolioManager(double initialCapital, double singleMaxPct, double cashBufferPct) {
        this(initialCapital, singleMaxPct, cashBufferPct, false);
    }

    /** 全参数: 初始资金 + 风控 + 逆向模式(恐慌时加仓)。 */
    public PortfolioManager(double initialCapital, double singleMaxPct,
                             double cashBufferPct, boolean contrarian) {
        this(initialCapital, singleMaxPct, cashBufferPct, contrarian, null);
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
     * 执行当日全部订单（两阶段: 先退出/调仓→再等额分配入场）。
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
        LOG.info("Portfolio: applying {} orders, nav={}, cash={}, positions={}",
            orders.size(), round2(nav()), round2(availableCash()), positions().size());

        // Phase 1: 退出/调仓 — 释放现金
        for (Order o : orders) {
            switch (o) {
                case Exit  x -> { applyExit(x, snapshot, config, fillPrices); LOG.info("  EXIT {} reason={}", x.code(), x.reason()); }
                case Adjust a -> { applyAdjust(a, snapshot, config, fillPrices); LOG.info("  ADJUST {} type={} ratio={}", a.code(), a.type(), a.deltaRatio()); }
                default -> {}
            }
        }

        // Phase 2: 按 Sizer 计算结果权重分配入场资金
        int enterCount = 0;
        double totalIntended = 0;
        for (Order o : orders) {
            if (o instanceof Order.Enter e) { enterCount++; totalIntended += e.intendedCash(); }
        }
        if (enterCount > 0) {
            double reserve = cashBufferPct > 0 ? cashBufferPct * nav() : 0;
            double pool = Math.min(Math.max(0, availableCash() - reserve),
                singleMaxPct < 1.0 ? singleMaxPct * nav() * enterCount : Double.MAX_VALUE);
            for (Order o : orders) {
                if (o instanceof Order.Enter e) {
                    pendingEnterCount = enterCount;
                    // 有 intendedCash → 按比例分配；全为 0 → 等额分配
                    availableForEnters = totalIntended > 0
                        ? pool * e.intendedCash() / totalIntended
                        : pool / enterCount;
                    applyEnter(e, snapshot, config, fillPrices);
                    LOG.info("  ENTER {} {} @{} intendedCash={}",
                        e.code(), e.name(), round2(e.price()), round2(e.intendedCash()));
                }
            }
            pendingEnterCount = 0;
            availableForEnters = 0;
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

    /** 盈利退出次数。 */
    public int winningTrades() { return winningTrades; }
    /** 总退出次数。 */
    public int totalExits() { return totalExits; }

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

    private void applyEnter(Enter e, MarketSnapshot snapshot, BacktestConfig config,
                             Map<String, Double> fillPrices) {
        if (holdings.containsKey(e.code())) {
            LOG.debug("  跳过买入 {}({}) — 已持仓", e.code(), e.name());
            return;
        }

        double price = priceFor(e.code(), snapshot, fillPrices);
        if (!broker.isBuyableAt(e.code(), price, snapshot)) {
            LOG.debug("  跳过买入 {}({}) — 不可买入 @{}", e.code(), e.name(), round2(price));
            return;
        }

        // 等额分配: 每只买入占 availableForEnters / pendingEnterCount
        double cashSlice = pendingEnterCount > 0
            ? Math.max(0, Math.min(availableForEnters, availableCash()))
            : Math.max(0, Math.min(e.intendedCash() > 0 ? e.intendedCash() : availableCash(), availableCash()));
        if (cashSlice <= 0) return;

        // A股整手交易: 买入按 100 股整数倍, 不足 1 手跳过
        double estInvest = cashSlice - broker.buyFee(cashSlice);
        long lots = (long) Math.floor(estInvest / price / 100);
        if (lots <= 0) return;
        double shares = lots * 100;
        double invest = shares * price;
        double fee = broker.buyFee(invest);
        cash -= (invest + fee);
        todayFees += fee;
        var pos = new Position(e.code(), e.name(), "", shares, price,
            snapshot.date(), snapshot.date().plusDays(1), price);
        holdings.put(e.code(), pos);
        todayOrders.add(e);
        LOG.info(String.format("  买入 %s(%s) %.0f股 @%.2f 投入%.2f 费%.2f 剩现金%.2f [%s]",
            e.code(), e.name(), shares, price, invest, fee, cash, e.reason()));
    }

    private void applyExit(Exit x, MarketSnapshot snapshot, BacktestConfig config,
                            Map<String, Double> fillPrices) {
        var pos = holdings.get(x.code());
        if (pos == null) return;

        double price = priceFor(x.code(), snapshot, fillPrices);
        if (!broker.isSellableAt(pos, price, snapshot)) {
            LOG.debug("  跳过卖出 {} — 不可卖出 @{}", x.code(), round2(price));
            return;
        }

        // A股整手交易: 按 100 股整数倍卖出; 持仓不足 1 手(零股)时一次性全部卖出
        long lots = (long) Math.floor(pos.shares() / 100);
        double sellShares = lots > 0 ? lots * 100 : pos.shares();
        double proceeds = sellShares * price;
        double fee = broker.sellFee(proceeds);
        double realizedRet = pos.avgCost() > 0 ? (price - pos.avgCost()) / pos.avgCost() : 0;
        cash += proceeds - fee;
        todayFees += fee;
        holdings.remove(x.code());
        todayOrders.add(x);
        totalExits++;
        if (realizedRet > 0) winningTrades++;
        LOG.info(String.format("  卖出 %s(%s) %.0f股 @%.2f 得%.2f 费%.2f 收益%.1f%% 剩现金%.2f [%s]",
            x.code(), pos.name(), sellShares, price, proceeds, fee, realizedRet * 100, cash, x.detail()));
    }

    private void applyAdjust(Adjust a, MarketSnapshot snapshot, BacktestConfig config,
                              Map<String, Double> fillPrices) {
        var pos = holdings.get(a.code());
        if (pos == null || snapshot.isSuspended(a.code())) return;

        double price = priceFor(a.code(), snapshot, fillPrices);
        if (price <= 0) return;

        if (a.type() == AdjustType.ADD) {
            double additionalInvest = pos.marketValue() * a.deltaRatio();
            if (additionalInvest > availableCash()) additionalInvest = availableCash();
            if (additionalInvest <= 0) return;
            double estInvest = additionalInvest - broker.buyFee(additionalInvest);
            long lots = (long) Math.floor(estInvest / price / 100);
            if (lots <= 0) return;
            double newShares = lots * 100;
            double invest = newShares * price;
            double fee = broker.buyFee(invest);
            double newAvgCost = (pos.avgCost() * pos.shares() + price * newShares) / (pos.shares() + newShares);
            var updated = new Position(pos.code(), pos.name(), pos.strategyId(),
                pos.shares() + newShares, newAvgCost,
                pos.entryDate(), pos.availableDate(), price,
                pos.initialShares(), pos.monitoringCost()); // 保留初始底仓数据
            updated.bumpAddCount();
            holdings.put(pos.code(), updated);
            cash -= (invest + fee);
            todayFees += fee;
            todayOrders.add(a);
            LOG.info(String.format("  加仓 %s(%s) +%.0f股 @%.2f 追加%.2f 费%.2f 剩现金%.2f [%s]",
                pos.code(), pos.name(), newShares, price, additionalInvest, fee, cash, a.reason()));
        } else if (a.type() == AdjustType.REDUCE) {
            double reduceShares = pos.shares() * a.deltaRatio();
            if (reduceShares <= 0) return;
            // A股整手交易: 减仓按 100 股整数倍; 不足 1 手不减, 清仓时全卖
            long lots = (long) Math.floor(reduceShares / 100);
            if (lots <= 0) return;
            reduceShares = Math.min(lots * 100, pos.shares());
            double proceeds = reduceShares * price;
            double fee = broker.sellFee(proceeds);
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

    private static double round2(double v) { return Math.round(v * 100) / 100.0; }
}
