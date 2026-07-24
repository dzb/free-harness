package com.jujin.agent.backtest;

import com.jujin.agent.backtest.trade.Order;
import com.jujin.agent.backtest.trade.Order.Enter;
import com.jujin.agent.backtest.trade.Order.Exit;
import com.jujin.agent.backtest.trade.Order.Adjust;
import com.jujin.agent.backtest.trade.AdjustType;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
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
    private final LinkedHashMap<String, Position> holdings = new LinkedHashMap<>();
    private final List<Order> todayOrders = new ArrayList<>();
    private double todayFees;

    /** 本次 apply 批次的买入指令数 — 用于等额资金分配。 */
    private transient int pendingEnterCount;
    /** 处理完退出/调仓后、买入前的可用现金 — 等额分配基数。 */
    private transient double availableForEnters;

    /** 半凯利表: scoreBucket → kelly_fraction，加载自 kelly.json。 */
    private static final Map<Integer, Double> KELLY = loadKelly();

    @SuppressWarnings("unchecked")
    private static Map<Integer, Double> loadKelly() {
        try {
            var path = Path.of(System.getProperty("user.home"),
                ".freeway-agent", "store", "calibration", "kelly.json");
            if (Files.exists(path)) {
                var root = JsonUtils.parseObject(Files.readString(path));
                var table = root.getObject("tables").getObject("20");
                if (table != null) {
                    var buckets = table.getArray("buckets");
                    var map = new LinkedHashMap<Integer, Double>();
                    for (int i = 0; i < buckets.size(); i++) {
                        var o = buckets.getObject(i);
                        var sb = o.getInt("scoreBucket");
                        var kl = o.getDouble("kelly");
                        if (sb != null && kl != null) {
                            map.put(sb, kl);
                        }
                    }
                    if (!map.isEmpty()) {
                        LOG.info("Kelly table loaded: {} buckets", map.size());
                        return Collections.unmodifiableMap(map);
                    }
                }
            }
        } catch (Exception e) {
            LOG.warn("Failed to load kelly.json: {}", e.getMessage());
        }
        return Map.of();
    }

    /** 半凯利: kelly × 0.5，按 score 向下取最近分桶。找不到则返回 -1。 */
    private static double halfKellyFactor(int score) {
        if (KELLY.isEmpty()) return -1;
        int best = -1;
        for (int bucket : KELLY.keySet()) {
            if (bucket <= score && bucket > best) best = bucket;
        }
        Double k = best >= 0 ? KELLY.get(best) : null;
        return k != null ? k * 0.5 : -1;
    }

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
        this.cash = initialCapital;
        this.singleMaxPct = singleMaxPct;
        this.cashBufferPct = cashBufferPct;
        this.contrarian = contrarian;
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
        LOG.info("Portfolio: applying {} orders, nav=%.2f, cash=%.2f, positions={}"
            .formatted(orders.size(), nav(), availableCash(), positions().size()));

        // Phase 1: 退出/调仓 — 释放现金
        for (Order o : orders) {
            switch (o) {
                case Exit  x -> { applyExit(x, snapshot, config, fillPrices); LOG.info("  EXIT {} reason={}", x.code(), x.reason()); }
                case Adjust a -> { applyAdjust(a, snapshot, config, fillPrices); LOG.info("  ADJUST {} type={} ratio={}", a.code(), a.type(), a.deltaRatio()); }
                default -> {}
            }
        }

        // Phase 2: 按 EntryMode 权重分配入场资金 × 市场状态系数
        int enterCount = 0;
        double totalWeight = 0;
        for (Order o : orders) {
            if (o instanceof Order.Enter e) { enterCount++; totalWeight += weight(e); }
        }
        if (enterCount > 0 && totalWeight > 0) {
            double pool = Math.min(availableCash(),
                singleMaxPct < 1.0 ? singleMaxPct * nav() * enterCount : Double.MAX_VALUE);
            double multiplier = contrarian ? deployMultiplier(snapshot) : 1.0;
            for (Order o : orders) {
                if (o instanceof Order.Enter e) {
                    pendingEnterCount = enterCount;
                    availableForEnters = pool * weight(e) / totalWeight * multiplier;
                    applyEnter(e, snapshot, config, fillPrices);
                    LOG.info("  ENTER {} {}@%.2f mode={}".formatted(e.code(), e.name(), e.price(), e.mode()));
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

    /**
     * 市场状态 → 入场资金倍率。
     * <p>U 形曲线: 正常=1.0, 弱市=0.75(储备弹药), 熊市=0.5(保命),
     * 极端恐慌=1.5(血溅街头→别人恐惧我贪婪)。
     */
    static double deployMultiplier(MarketSnapshot snapshot) {
        double score = snapshot.timingScore();
        double dd = snapshot.benchmarkDrawdown60d();
        // 极端恐慌: 择时崩溃 + 深度回撤 → 加倍仓位 (别人恐惧我贪婪)
        if (score < 20 || dd > 0.25) return 1.5;
        // 熊市: 轻仓保命
        if (score < 40 || dd > 0.15) return 0.5;
        // 弱市/回调: 留弹药
        if (score < 60) return 0.75;
        return 1.0;
    }

    /**
     * EntryMode → 资金分配权重。
     * <p>优先使用半凯利（按 score 查 kelly.json × 0.5），
     * 若无凯利表则回退到旧的硬编码权重：FULL=1.0, HALF=0.5, QUARTER=0.25, SCALING=0.5。
     */
    private static double weight(Order.Enter e) {
        double hk = halfKellyFactor(e.score());
        if (hk > 0) return hk;
        return switch (e.mode()) {
            case FULL    -> 1.0;
            case HALF    -> 0.5;
            case QUARTER -> 0.25;
            case SCALING -> 0.5;
        };
    }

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
        // 防御：已有持仓的股票不能再买入（策略层应已过滤，这里兜底）
        if (holdings.containsKey(e.code())) {
            LOG.debug("  跳过买入 {}({}) — 已持仓", e.code(), e.name());
            return;
        }
        double price = priceFor(e.code(), snapshot, fillPrices);
        if (price <= 0 || snapshot.isSuspended(e.code())) {
            LOG.debug("  跳过买入 {}({}) — 停牌或无收盘价", e.code(), e.name());
            return;
        }
        if (isLimitUp(e.code(), price, snapshot)) {
            LOG.debug("  跳过买入 {}({}) — 涨停无法买入", e.code(), e.name());
            return;
        }

        // 等额分配: 每只买入占 availableForEnters / pendingEnterCount
        double cashSlice = pendingEnterCount > 0
            ? Math.max(0, Math.min(availableForEnters, availableCash()))
            : e.shares() * price;
        if (cashSlice <= 0) return;

        double fee = cashSlice * (config.commission() + config.slippage());
        double invest = cashSlice - fee;
        if (invest <= 0) return;
        double shares = invest / price;
        cash -= cashSlice;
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
                pos.entryDate(), pos.availableDate(), price,
                pos.initialShares(), pos.monitoringCost()); // 保留初始底仓数据
            updated.bumpAddCount();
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
