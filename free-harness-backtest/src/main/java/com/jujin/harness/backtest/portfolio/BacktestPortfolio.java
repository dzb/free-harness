package com.jujin.harness.backtest.portfolio;
import com.jujin.harness.backtest.engine.BacktestConfig;
import com.jujin.harness.backtest.execution.Broker;
import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Order.Adjust;
import com.jujin.harness.backtest.execution.Order.Enter;
import com.jujin.harness.backtest.execution.Order.Exit;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.execution.DefaultBroker;
import com.jujin.harness.backtest.execution.MarketDataAccess;
import com.jujin.harness.backtest.report.BacktestMetrics;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.CorporateEventStore;

import com.jujin.harness.backtest.execution.AdjustType;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.Fill;
import com.jujin.harness.backtest.execution.Fill.FillType;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.backtest.execution.Order.Adjust;
import com.jujin.harness.backtest.execution.Order.Enter;
import com.jujin.harness.backtest.execution.Order.Exit;
import java.time.LocalDate;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * 组合管理器 — 持仓状态机。
 *
 * <p>职责：执行订单、扣除费用、T+1 验证、每日估值。
 * 不参与任何交易决策。
 */
public final class BacktestPortfolio {

    private static final Logger LOG = LoggerFactory.getLogger(BacktestPortfolio.class);

    /**
     * 金字塔仓位管理参数 — 小底仓试错, 盈利加仓, 亏损止损, 盈利回撤止盈。
     */
    public record PyramidParams(
        int baseLots,          // 底仓手数 (1 手 = 100 股)
        double addProfitPct,   // 浮盈达到该比例才加仓 (不获利不加仓)
        int addIntervalDays,   // 两次加仓最小间隔(交易日)
        int addMax,            // 最大加仓次数 (手数按 1/2/4 递增)
        double firstAddPct,    // 首次加仓目标金额 = 组合净值 × 该比例
        double stopLossPct,    // 持仓亏损超过该比例全部止损
        double trailingPct,    // 盈利持仓从峰值回撤该比例 → 重仓减半/轻仓清仓
        double trailingExitPct,// 盈利持仓从峰值继续回撤到该比例 → 全部清仓
        double trailingFullExitBelowPct, // 持仓市值低于组合该比例时, 回撤直接全清
        double wideStopLossPct // 20cm 股(创业/科创)放宽止损, 0=关闭(回退 stopLossPct)
    ) {
        /** 九参兼容构造 — wideStopLossPct 默认为 0(关闭, 行为与旧版一致)。 */
        public PyramidParams(int baseLots, double addProfitPct, int addIntervalDays,
                             int addMax, double firstAddPct, double stopLossPct,
                             double trailingPct, double trailingExitPct,
                             double trailingFullExitBelowPct) {
            this(baseLots, addProfitPct, addIntervalDays, addMax, firstAddPct,
                 stopLossPct, trailingPct, trailingExitPct, trailingFullExitBelowPct, 0);
        }
        /**
         * A 兜底参数(复现 v1 验证结果): 5%浮盈加仓/首加约1手/1-2-4递增/
         * -20%止损/峰值回撤20%直接清仓。B 探索配置(15%回撤+评分双确认)由调用方显式传入。
         */
        public static final PyramidParams DEFAULT =
            new PyramidParams(1, 0.05, 1, 4, 0.001, 0.20, 0.20, 0.20, 0.10);

    }

    /**
     * 20cm 大波动股 — 创业板(300/301)与科创板(688), 日涨跌幅 ±20%。
     * 固定小止损在这些票上等于噪音止损, 需放宽止损 + 降首仓。
     */
    public static boolean isWideSwingCode(String code) {
        if (code == null) return false;
        String c = code.strip();
        // 兼容 SH300XXX / SZ300XXX 等带前缀写法
        String digits = c.replaceAll("^\\D+", "");
        return digits.startsWith("300") || digits.startsWith("301") || digits.startsWith("688");
    }

    private double cash;
    /** 本轮回测已应用的公司行动；事件表同一 (code, exDate) 只入账一次。 */
    private final Set<String> appliedCorporateActions = new HashSet<>();
    private int appliedCorporateEventCount;
    private final Set<String> corporateActionCodes = new HashSet<>();
    /** 本轮回测曾持有的全部代码（公司行动覆盖统计用）。 */
    private final Set<String> heldCodes = new HashSet<>();
    private final double singleMaxPct;   // 单票上限(1.0=无限制)
    private final double cashBufferPct;  // 现金缓冲(0.0=无缓冲)
    private final boolean contrarian;    // true=价值逆向(恐慌时加仓)
    private final Broker broker;         // 可插拔执行规则（涨跌停/费率）
    private final PyramidParams pyramid; // 金字塔仓位管理参数
    private final LinkedHashMap<String, Position> holdings = new LinkedHashMap<>();
    private final Map<String, LocalDate> lastAddDate = new HashMap<>();
    private final Map<String, Integer> lastAddLots = new HashMap<>();
    /** 已执行"回撤减半"的持仓 — 每只只减半一次。 */
    private final Set<String> reducedHalf = new HashSet<>();
    private final List<Order> todayOrders = new ArrayList<>();
    /** 当日真实成交流水（实际股数/价格/费用；与策略订单意图分开）。 */
    private final List<Fill> todayFills = new ArrayList<>();
    private double todayFees;

    /** 盈利交易计数（用于 tradeWinRate）。 */
    private int winningTrades;
    /** 总交易退出计数。 */
    private int totalExits;
    /** 已实现盈亏（按代码累计）——收益归因的"已卖出"部分。 */
    private final Map<String, Double> realizedPnlByCode = new LinkedHashMap<>();
    /** 当前持仓周期的累计已实现盈亏（部分卖出累加；清仓判定 winningTrades 后移除）。 */
    private final Map<String, Double> positionCyclePnl = new LinkedHashMap<>();

    /** 全参数: 初始资金 + 风控 + 逆向模式 + 可插拔 Broker。 */
    public BacktestPortfolio(double initialCapital, double singleMaxPct,
                             double cashBufferPct, boolean contrarian,
                             Broker broker) {
        this(initialCapital, singleMaxPct, cashBufferPct, contrarian, broker, PyramidParams.DEFAULT);
    }

    /** 全参数: 初始资金 + 风控 + 逆向模式 + 可插拔 Broker + 金字塔仓位参数。 */
    public BacktestPortfolio(double initialCapital, double singleMaxPct,
                             double cashBufferPct, boolean contrarian,
                             Broker broker, PyramidParams pyramid) {
        this.cash = initialCapital;
        this.singleMaxPct = singleMaxPct;
        this.cashBufferPct = cashBufferPct;
        this.contrarian = contrarian;
        this.broker = broker != null ? broker : DefaultBroker.standard();
        this.pyramid = pyramid != null ? pyramid : PyramidParams.DEFAULT;
    }

    // Kelly table and halfKellyFactor removed — sizing now via Sizer interface

    // 等额分配（EQUAL_WEIGHT_ENABLED / pendingEnterCount / availableForEnters）已删除——
    // 写后从未被读（死代码，审计 2026-11-18 P3）；实际资金分配走 intendedCash 比例路径

    /** 无仓位上限(兼容旧调用方, 单票100%/无缓冲 = 现状行为)。 */
    public BacktestPortfolio(double initialCapital) {
        this(initialCapital, 1.0, 0.0, false);
    }

    /** 带风控上限。 */
    public BacktestPortfolio(double initialCapital, double singleMaxPct, double cashBufferPct) {
        this(initialCapital, singleMaxPct, cashBufferPct, false);
    }

    /** 全参数: 初始资金 + 风控 + 逆向模式(恐慌时加仓)。 */
    public BacktestPortfolio(double initialCapital, double singleMaxPct,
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
    /**
     * 应用当日除权除息事件：先调整股数/现金，再由管线估值和风控。
     * 送转按持股数增发，现金分红进现金，配股在现金足够时按比例认购。
     */
    public void applyCorporateActions(LocalDate date, MarketDataAccess source, Market market) {
        if (source == null || date == null || holdings.isEmpty()) return;
        for (var pos : List.copyOf(holdings.values())) {
            for (var event : source.corporateEvents(pos.code(), market, date)) {
                String key = pos.code() + "|" + event.exDate() + "|" + event.source();
                if (!appliedCorporateActions.add(key)) continue;
                applyCorporateAction(pos, event);
            }
        }
    }

    private void applyCorporateAction(Position pos, CorporateEventStore.CorporateEvent event) {
        double oldShares = pos.shares();
        if (oldShares <= 0) return;
        appliedCorporateEventCount++;
        corporateActionCodes.add(pos.code());
        double dividend = event.dividendPerShare().doubleValue();
        if (dividend > 0) {
            cash += oldShares * dividend;
        }

        double bonusRatio = event.perShareBonus().doubleValue();
        double newShares = oldShares * (1.0 + Math.max(0, bonusRatio));
        double addedCost = 0;
        double rightsRatio = event.allotmentRatio().doubleValue();
        double rightsPrice = event.allotmentPrice().doubleValue();
        if (rightsRatio > 0 && rightsPrice > 0) {
            double rightsShares = Math.floor(oldShares * rightsRatio);
            double rightsCost = rightsShares * rightsPrice;
            if (rightsShares > 0 && rightsCost <= availableCash()) {
                cash -= rightsCost;
                newShares += rightsShares;
                addedCost = rightsCost;
            } else if (rightsShares > 0) {
                LOG.warn("  跳过配股 {}({}) — 现金不足 need={} cash={}",
                    pos.code(), pos.name(), BacktestMetrics.round2(rightsCost),
                    BacktestMetrics.round2(availableCash()));
            }
        }
        if (newShares <= 0) return;

        double factor = oldShares / newShares;
        double newAvgCost = (pos.avgCost() * oldShares + addedCost) / newShares;
        var updated = pos.withCorporateAction(newShares, newAvgCost,
            pos.initialShares() * newShares / oldShares,
            pos.monitoringCost() * factor,
            pos.peakPrice() * factor,
            pos.trailingReducedShares() * newShares / oldShares);
        holdings.put(pos.code(), updated);
        LOG.info("  公司行动 {}({}) {} 送转{} 分红{} 配股{} → 股数{} 成本{} 现金{}",
            pos.code(), pos.name(), event.exDate(), bonusRatio, dividend, rightsRatio,
            BacktestMetrics.round2(newShares), BacktestMetrics.round2(newAvgCost),
            BacktestMetrics.round2(cash));
    }

    public void apply(List<Order> orders, MarketSnapshot snapshot, BacktestConfig config) {
        apply(orders, snapshot, config, null, null);
    }

    /**
     * 开始新交易日 — 清空昨日遗留的订单/费用记录。
     * 必须在每日撮合前调用: 无成交日也必须清空, 否则昨日订单会被重复记入今日记录。
     */
    public void beginDay() {
        todayOrders.clear();
        todayFills.clear();
        todayFees = 0;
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
        apply(orders, snapshot, config, fillPrices, null);
    }

    /**
     * @param signalDates 订单 → 信号生成日（IdentityHashMap；null 时回落到成交日）。
     *                    用于流水保留真实信号日期，而不是从成交日猜测。
     */
    public void apply(List<Order> orders, MarketSnapshot snapshot, BacktestConfig config,
                       Map<String, Double> fillPrices, Map<Order, LocalDate> signalDates) {
        apply(orders, snapshot, config, fillPrices, signalDates, null);
    }

    /** 成交流水额外保留原订单标识（由管道分配，便于与信号逐笔对账）。 */
    public void apply(List<Order> orders, MarketSnapshot snapshot, BacktestConfig config,
                       Map<String, Double> fillPrices, Map<Order, LocalDate> signalDates,
                       Map<Order, String> orderIds) {
        apply(orders, snapshot, config, fillPrices, signalDates, orderIds, null);
    }

    /** @param fillTimes 订单 → 成交时间/来源；null 时回退 09:30 模型开盘。 */
    public void apply(List<Order> orders, MarketSnapshot snapshot, BacktestConfig config,
                       Map<String, Double> fillPrices, Map<Order, LocalDate> signalDates,
                       Map<Order, String> orderIds,
                       Map<Order, MarketDataAccess.FillTime> fillTimes) {
        todayOrders.clear();
        todayFills.clear();
        todayFees = 0;
        LOG.info("Portfolio: applying {} orders, nav={}, cash={}, positions={}",
            orders.size(), BacktestMetrics.round2(nav()), BacktestMetrics.round2(availableCash()), positions().size());

        // Phase 1: 退出/调仓 — 释放现金
        for (Order o : orders) {
            switch (o) {
                case Exit  x -> { applyExit(x, snapshot, config, fillPrices, signalDates, orderIds, fillTimes); LOG.info("  EXIT {} reason={}", x.code(), x.reason()); }
                case Adjust a -> { applyAdjust(a, snapshot, config, fillPrices, signalDates, orderIds, fillTimes); LOG.info("  ADJUST {} type={} ratio={}", a.code(), a.type(), a.deltaRatio()); }
                default -> {}
            }
        }

        // Phase 2: 入场——资金分配由 applyEnter 内的 Sizer 决定（旧"等额/按比例"
        // 分配字段从未被读，死代码已删——审计 2026-11-18 P3）
        for (Order o : orders) {
            if (o instanceof Order.Enter e) {
                applyEnter(e, snapshot, config, fillPrices, signalDates, orderIds, fillTimes);
                LOG.info("  ENTER {} {} @{} intendedCash={}",
                    e.code(), e.name(), BacktestMetrics.round2(e.price()), BacktestMetrics.round2(e.intendedCash()));
            }
        }

    }

    /**
     * 每日风控与金字塔加仓评估 — 基于当日收盘(重估后)生成订单, 次日开盘由 Pipeline 执行。
     * 与策略订单同一条 T+1 成交路径, 消除当日快照价成交的前视偏差。
     */
    public List<Order> generateRiskOrders(MarketSnapshot snapshot, LocalDate date) {
        var orders = new ArrayList<Order>();

        // 风控: 亏损止损 + 盈利回撤止盈/减半
        for (var pos : List.copyOf(holdings.values())) {
            double price = snapshot.price(pos.code());
            if (price <= 0 || !broker.isSellableAt(pos, price, snapshot)) continue;
            double dd = pos.peakPrice() > 0 ? price / pos.peakPrice() - 1 : 0;
            // 20cm 股(创业 300/301、科创 688)日波幅大, 固定小止损=噪音止损, 按放宽止损执行
            double stopPct = pyramid.stopLossPct();
            if (pyramid.wideStopLossPct() > 0 && isWideSwingCode(pos.code()))
                stopPct = Math.max(stopPct, pyramid.wideStopLossPct());
            if (pos.returnPct() <= -stopPct) {
                orders.add(new Exit(pos.code(), ExitReason.STOP_LOSS,
                    String.format("止损 %.0f%%", pos.returnPct() * 100)));
            } else if (pos.peakPrice() > pos.avgCost() && dd <= -pyramid.trailingExitPct()) {
                orders.add(new Exit(pos.code(), ExitReason.TAKE_PROFIT,
                    String.format("回撤清仓 %.0f%%", dd * 100)));
            } else if (pos.peakPrice() > pos.avgCost() && dd <= -pyramid.trailingPct()) {
                // 峰值回撤 15%: 每只只减半一次(防止反复减半蚕食仓位); 已减半则持有等 -20% 清仓
                if (!reducedHalf.contains(pos.code())) {
                    orders.add(new Adjust(pos.code(), AdjustType.REDUCE, 0.5,
                        String.format("回撤减半 %.0f%%", dd * 100)));
                    // 只在真实成交时标记（见 applyAdjust）；缺开盘价被丢弃的订单不能消费减半机会
                }
            }
        }

        // 金字塔加仓: 浮盈达标 + 间隔满足, 手数按 1/2/4 递增
        for (var pos : List.copyOf(holdings.values())) {
            if (pos.addCount() >= pyramid.addMax()) continue;
            var last = lastAddDate.get(pos.code());
            if (last != null && date.isBefore(last.plusDays(pyramid.addIntervalDays()))) {
                continue;
            }
            if (pos.returnPct() < pyramid.addProfitPct()) continue; // 不获利不加仓
            int lots;
            if (pos.addCount() == 0) {
                lots = (int) Math.max(1,
                    Math.floor(nav() * pyramid.firstAddPct() / snapshot.price(pos.code()) / 100));
            } else {
                lots = lastAddLots.getOrDefault(pos.code(), pyramid.baseLots()) * 2;
            }
            // 单票上限保护: 加仓后市值不得超过 singleMaxPct×净值 (价值20%/GARP15%, 动量无上限)
            if (singleMaxPct < 1.0) {
                double price = snapshot.price(pos.code());
                double capLots = Math.floor(
                    (singleMaxPct * nav() - pos.marketValue()) / price / 100);
                lots = (int) Math.min(lots, Math.max(0, capLots));
                if (lots <= 0) continue;
            }
            orders.add(new Adjust(pos.code(), AdjustType.ADD, 0,
                String.format("盈利加仓 +%d手", lots), lots));
        }
        return orders;
    }

    /** 按当日收盘价重估全部持仓。 */
    public void revalue(MarketSnapshot snapshot) {
        for (var pos : holdings.values()) {
            double price = snapshot.price(pos.code());
            boolean suspended = snapshot.isSuspended(pos.code());
            pos.markPrice(price > 0 ? price : pos.currentPrice(), suspended);
        }
    }


    // ── 访问器 ──────────────────────────────────────

    public double nav() {
        double mv = 0;
        for (var pos : holdings.values()) mv += pos.marketValue();
        return cash + mv;
    }

    public double availableCash() { return cash; }

    /**
     * 可用于买入的现金 = 现金 − 当前净值 × 现金缓冲。缓冲在成交时按当时净值计算，
     * 卖出/止损不受限制；买入、加仓、回补都受同一约束（B5）。
     */
    public double availableForBuys() {
        return Math.max(0, cash - nav() * Math.max(0, cashBufferPct));
    }

    public List<Position> positions() { return List.copyOf(holdings.values()); }

    /** 已实现盈亏（按代码；含完整卖出与减仓）。 */
    public Map<String, Double> realizedPnlByCode() { return Map.copyOf(realizedPnlByCode); }

    public List<Order> executedToday() { return List.copyOf(todayOrders); }

    /** 当日真实成交流水。 */
    public List<Fill> fillsToday() { return List.copyOf(todayFills); }

    /** 已应用公司行动事件数 / 受影响持仓数（结果披露用）。 */
    public int appliedCorporateEventCount() { return appliedCorporateEventCount; }
    public Set<String> corporateActionCodes() { return Set.copyOf(corporateActionCodes); }
    public Set<String> heldCodes() { return Set.copyOf(heldCodes); }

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

    private String orderId(Order o, Map<Order, String> orderIds) {
        if (orderIds == null) return "";
        return orderIds.getOrDefault(o, "");
    }

    private MarketDataAccess.FillTime fillTime(Order o, LocalDate date,
                                               Map<Order, MarketDataAccess.FillTime> fillTimes) {
        if (fillTimes != null) {
            var t = fillTimes.get(o);
            if (t != null) return t;
        }
        return new MarketDataAccess.FillTime(date.atTime(9, 30), "MODEL_OPEN");
    }

    private LocalDate signalDate(Order o, LocalDate fillDate,
                                 Map<Order, LocalDate> signalDates) {
        if (signalDates != null) {
            var d = signalDates.get(o);
            if (d != null) return d;
        }
        return fillDate;
    }

    /** 按日成交量参与率上限可成交的最大整手股数；不限制/未知返回 POSITIVE_INFINITY。 */
    private double participationCapShares(String code, MarketSnapshot snapshot) {
        if (snapshot == null || snapshot.fallback() == null) return Double.POSITIVE_INFINITY;
        if (broker.maxParticipation() >= 1.0) return Double.POSITIVE_INFINITY;
        double vol = snapshot.fallback().volume(code, snapshot.market(), snapshot.date());
        if (vol < 0) return Double.POSITIVE_INFINITY;
        return Math.floor(vol * broker.maxParticipation() / 100.0) * 100.0;
    }

    private void applyEnter(Enter e, MarketSnapshot snapshot, BacktestConfig config,
                             Map<String, Double> fillPrices, Map<Order, LocalDate> signalDates,
                             Map<Order, String> orderIds,
                             Map<Order, MarketDataAccess.FillTime> fillTimes) {
        if (holdings.containsKey(e.code())) {
            LOG.debug("  跳过买入 {}({}) — 已持仓", e.code(), e.name());
            return;
        }

        double price = priceFor(e.code(), snapshot, fillPrices);
        if (!broker.isBuyableAt(e.code(), price, snapshot)) {
            LOG.debug("  跳过买入 {}({}) — 不可买入 @{}", e.code(), e.name(), BacktestMetrics.round2(price));
            return;
        }

        // 建仓手数: targetLots 优先；否则 intendedCash>0 按预算买整手（含费用余量），
        // 再否则沿用最小手数底仓。
        double shares;
        if (e.targetLots() > 0) {
            shares = e.targetLots() * 100;
        } else if (e.intendedCash() > 0) {
            double budget = Math.min(e.intendedCash(), availableForBuys());
            if (singleMaxPct < 1.0) budget = Math.min(budget, singleMaxPct * nav());
            long lots = (long) Math.floor(budget / price / 100);
            while (lots > 0) {
                double inv = lots * 100 * price;
                if (inv + broker.buyFee(inv, snapshot.date()) <= budget + 1e-9) break;
                lots--;
            }
            shares = lots * 100;
        } else {
            shares = pyramid.baseLots() * 100;
        }
        // 单票上限保护: 目标手数超过单票上限时截断
        if (singleMaxPct < 1.0) {
            double capShares = Math.floor(singleMaxPct * nav() / price / 100) * 100;
            shares = Math.min(shares, Math.max(0, capShares));
        }
        shares = Math.min(shares, participationCapShares(e.code(), snapshot));
        if (shares < 100) return; // 参与率截断后不足 100 股不成交
        double invest = shares * price;
        double fee = broker.buyFee(invest, snapshot.date());
        if (invest + fee > availableForBuys()) return;
        cash -= (invest + fee);
        todayFees += fee;
        var pos = new Position(e.code(), e.name(), "", shares, price,
            snapshot.date(), snapshot.date().plusDays(1), price);
        holdings.put(e.code(), pos);
        positionCyclePnl.put(e.code(), 0.0); // 新持仓周期重置；realizedPnlByCode 跨周期累计保留
        heldCodes.add(e.code());
        // 新的持仓周期：上一轮减半标记与加仓节奏不得带入
        reducedHalf.remove(e.code());
        lastAddDate.remove(e.code());
        lastAddLots.remove(e.code());
        todayOrders.add(e);
        var ftE = fillTime(e, snapshot.date(), fillTimes);
        todayFills.add(new Fill(signalDate(e, snapshot.date(), signalDates), snapshot.date(),
            orderId(e, orderIds), ftE.at(), ftE.source(),
            e.code(), e.name(), FillType.ENTER, shares, price, invest, fee, e.reason()));
        LOG.info("  买入 {}({}) {}股 @{} 投入{} 费{} 剩现金{} [{}]",
            e.code(), e.name(), Math.round(shares), BacktestMetrics.round2(price), BacktestMetrics.round2(invest), BacktestMetrics.round2(fee), BacktestMetrics.round2(cash), e.reason());
    }

    private void applyExit(Exit x, MarketSnapshot snapshot, BacktestConfig config,
                            Map<String, Double> fillPrices, Map<Order, LocalDate> signalDates,
                            Map<Order, String> orderIds,
                            Map<Order, MarketDataAccess.FillTime> fillTimes) {
        var pos = holdings.get(x.code());
        if (pos == null) return;

        double price = priceFor(x.code(), snapshot, fillPrices);
        if (!broker.isSellableAt(pos, price, snapshot)) {
            LOG.debug("  跳过卖出 {} — 不可卖出 @{}", x.code(), BacktestMetrics.round2(price));
            return;
        }

        // A 股零股可随一次性清仓全部卖出；参与率上限触及时部分成交（持仓<100 股全卖）
        double capShares = participationCapShares(x.code(), snapshot);
        double sellShares = pos.shares();
        if (sellShares > capShares && sellShares >= 100) {
            sellShares = capShares;
            if (sellShares < 100) {
                LOG.warn("  跳过卖出 {}({}) — 参与率上限可成交量不足 100 股",
                    x.code(), pos.name());
                return;
            }
        }
        double proceeds = sellShares * price;
        double fee = broker.sellFee(proceeds, snapshot.date());
        if (proceeds - fee < 0) {
            LOG.warn("  跳过卖出 {}({}) — 卖出净额 {}-{} < 0，保留持仓",
                x.code(), pos.name(), BacktestMetrics.round2(proceeds),
                BacktestMetrics.round2(fee));
            return;
        }
        double realizedRet = pos.avgCost() > 0 ? (price - pos.avgCost()) / pos.avgCost() : 0;
        cash += proceeds - fee;
        todayFees += fee;
        boolean fullExit = sellShares >= pos.shares() - 1e-9;
        if (fullExit) {
            holdings.remove(x.code());
            reducedHalf.remove(x.code());
        } else {
            var updated = pos.withShares(pos.shares() - sellShares, pos.avgCost());
            updated.markPrice(price, snapshot.isSuspended(x.code()));
            holdings.put(x.code(), updated);
        }
        todayOrders.add(x);
        var ftX = fillTime(x, snapshot.date(), fillTimes);
        todayFills.add(new Fill(signalDate(x, snapshot.date(), signalDates), snapshot.date(),
            orderId(x, orderIds), ftX.at(), ftX.source(),
            x.code(), pos.name(), FillType.EXIT, sellShares, price, proceeds, fee,
            x.reason().name() + (x.detail() == null ? "" : ": " + x.detail())));
        double sellPnl = (price - pos.avgCost()) * sellShares;
        realizedPnlByCode.merge(x.code(), sellPnl, Double::sum);
        double cyclePnl = positionCyclePnl.getOrDefault(x.code(), 0.0) + sellPnl;
        positionCyclePnl.put(x.code(), cyclePnl);
        if (fullExit) {
            totalExits++;
            if (cyclePnl > 0) winningTrades++; // 本轮持仓周期累计已实现盈亏
            positionCyclePnl.remove(x.code());
        }
        LOG.info("  卖出 {}({}) {}股 @{} 得{} 费{} 收益{}% 剩现金{} [{}]",
            x.code(), pos.name(), Math.round(sellShares), BacktestMetrics.round2(price), BacktestMetrics.round2(proceeds), BacktestMetrics.round2(fee), BacktestMetrics.round1(realizedRet * 100), BacktestMetrics.round2(cash), x.detail());
    }

    private void applyAdjust(Adjust a, MarketSnapshot snapshot, BacktestConfig config,
                              Map<String, Double> fillPrices, Map<Order, LocalDate> signalDates,
                              Map<Order, String> orderIds,
                              Map<Order, MarketDataAccess.FillTime> fillTimes) {
        var pos = holdings.get(a.code());
        if (pos == null || snapshot.isSuspended(a.code())) return;

        double price = priceFor(a.code(), snapshot, fillPrices);
        if (price <= 0) return;

        if (a.type() == AdjustType.ADD) {
            if (!broker.isBuyableAt(a.code(), price, snapshot)) return;
            if (a.lots() > 0) {
                pyramidAdd(pos, a.lots(), snapshot, config, fillPrices, a.reason(),
                    signalDate(a, snapshot.date(), signalDates), orderId(a, orderIds),
                    fillTime(a, snapshot.date(), fillTimes));
                return;
            }
            double additionalInvest = Math.min(pos.marketValue() * a.deltaRatio(), availableForBuys());
            if (additionalInvest <= 0) return;
            long lots = (long) Math.floor(additionalInvest / price / 100);
            // 留出费用余量；按整手下调直到 invest+fee 不超过可用现金
            while (lots > 0 && lots * 100.0 * price
                    + broker.buyFee(lots * 100.0 * price, snapshot.date()) > availableForBuys()) {
                lots--;
            }
            long capLots = (long) Math.floor(participationCapShares(a.code(), snapshot) / 100.0);
            lots = Math.min(lots, capLots);
            if (lots <= 0) return;
            double newShares = lots * 100;
            double invest = newShares * price;
            double fee = broker.buyFee(invest, snapshot.date());
            double newAvgCost = (pos.avgCost() * pos.shares() + price * newShares) / (pos.shares() + newShares);
            var updated = pos.withShares(pos.shares() + newShares, newAvgCost);
            updated.markPrice(price, snapshot.isSuspended(pos.code()));
            updated.bumpAddCount();
            holdings.put(pos.code(), updated);
            cash -= (invest + fee);
            todayFees += fee;
            todayOrders.add(a);
            var ftA = fillTime(a, snapshot.date(), fillTimes);
            todayFills.add(new Fill(signalDate(a, snapshot.date(), signalDates), snapshot.date(),
                orderId(a, orderIds), ftA.at(), ftA.source(),
                pos.code(), pos.name(), FillType.ADD, newShares, price, invest, fee, a.reason()));
            LOG.info("  加仓 {}({}) +{}股 @{} 追加{} 费{} 剩现金{} [{}]",
                pos.code(), pos.name(), Math.round(newShares), BacktestMetrics.round2(price), BacktestMetrics.round2(additionalInvest), BacktestMetrics.round2(fee), BacktestMetrics.round2(cash), a.reason());
        } else if (a.type() == AdjustType.REDUCE) {
            if (!broker.isSellableAt(pos, price, snapshot)) return;
            double reduceShares = pos.shares() * a.deltaRatio();
            if (reduceShares <= 0) return;
            // A股整手交易: 减仓按 100 股整数倍; 不足 1 手不减, 清仓时全卖
            long lots = (long) Math.floor(reduceShares / 100);
            if (lots <= 0) return;
            reduceShares = Math.min(lots * 100, pos.shares());
            double targetShares = reduceShares;
            double capShares = participationCapShares(a.code(), snapshot);
            if (reduceShares > capShares) {
                reduceShares = Math.floor(capShares / 100.0) * 100.0;
                if (reduceShares < 100) return;
            }
            boolean fullyFilled = reduceShares >= targetShares - 1e-9;
            double proceeds = reduceShares * price;
            double fee = broker.sellFee(proceeds, snapshot.date());
            if (proceeds - fee < 0) {
                LOG.warn("  跳过减仓 {}({}) — 净额 {}-{} < 0，保留持仓",
                    a.code(), pos.name(), BacktestMetrics.round2(proceeds),
                    BacktestMetrics.round2(fee));
                return;
            }
            cash += proceeds - fee;
            todayFees += fee;
            double sellPnl = (price - pos.avgCost()) * reduceShares;
            realizedPnlByCode.merge(pos.code(), sellPnl, Double::sum);
            double cyclePnl = positionCyclePnl.getOrDefault(pos.code(), 0.0) + sellPnl;
            positionCyclePnl.put(pos.code(), cyclePnl);
            boolean trailingReduce = a.reason() != null && a.reason().contains("回撤减半");
            boolean fullClose = pos.shares() - reduceShares <= 1e-9;
            if (fullClose) {
                holdings.remove(pos.code());
                reducedHalf.remove(pos.code());
                totalExits++;
                if (cyclePnl > 0) winningTrades++;
                positionCyclePnl.remove(pos.code());
            } else {
                var updated = pos.withShares(pos.shares() - reduceShares, pos.avgCost());
                updated.markPrice(price, snapshot.isSuspended(pos.code()));
                updated.recordReduced(reduceShares);
                holdings.put(pos.code(), updated);
                if (trailingReduce && fullyFilled) reducedHalf.add(pos.code());
            }
            todayOrders.add(a);
            var ftR = fillTime(a, snapshot.date(), fillTimes);
            todayFills.add(new Fill(signalDate(a, snapshot.date(), signalDates), snapshot.date(),
                orderId(a, orderIds), ftR.at(), ftR.source(),
                pos.code(), pos.name(), FillType.REDUCE, reduceShares, price, proceeds, fee, a.reason()));
            LOG.info("  减仓 {}({}) -{}股 @{} 得{} 费{} 剩现金{} [{}]",
                pos.code(), pos.name(), Math.round(reduceShares), BacktestMetrics.round2(price), BacktestMetrics.round2(proceeds), BacktestMetrics.round2(fee), BacktestMetrics.round2(cash), a.reason());
        } else if (a.type() == AdjustType.BUY_BACK) {
            if (!broker.isBuyableAt(a.code(), price, snapshot)) return;
            buyBack(pos, snapshot, config, fillPrices, a.reason(),
                signalDate(a, snapshot.date(), signalDates), orderId(a, orderIds),
                fillTime(a, snapshot.date(), fillTimes));
        }
    }

    /** 逆击回补 — 买回回撤减半时卖出的股数(整手, 受现金/单票上限约束)。 */
    private void buyBack(Position pos, MarketSnapshot snapshot, BacktestConfig config,
                         Map<String, Double> fillPrices, String reason, LocalDate signalDate,
                         String orderId, MarketDataAccess.FillTime fillTime) {
        double reduced = pos.trailingReducedShares();
        if (reduced <= 0) return;
        double price = priceFor(pos.code(), snapshot, fillPrices);
        if (price <= 0) return;
        if (!broker.isBuyableAt(pos.code(), price, snapshot)) return;
        long lots = (long) Math.floor(reduced / 100);
        if (lots <= 0) return;
        double maxValue = nav() * singleMaxPct;
        lots = Math.min(lots, (long) Math.floor((maxValue - pos.marketValue()) / price / 100));
        if (lots <= 0) return;
        lots = Math.min(lots, (long) Math.floor(participationCapShares(pos.code(), snapshot) / 100.0));
        if (lots <= 0) return;
        double invest = lots * 100.0 * price;
        double fee = broker.buyFee(invest, snapshot.date());
        if (invest + fee > availableForBuys()) {
            long cashLots = (long) Math.floor(availableForBuys() / price / 100);
            while (cashLots > 0 && cashLots * 100.0 * price
                    + broker.buyFee(cashLots * 100.0 * price, snapshot.date())
                    > availableForBuys()) {
                cashLots--;
            }
            if (cashLots <= 0) return;
            lots = cashLots;
            invest = lots * 100.0 * price;
            fee = broker.buyFee(invest, snapshot.date());
        }
        double newShares = lots * 100.0;
        double newAvgCost = (pos.avgCost() * pos.shares() + price * newShares)
            / (pos.shares() + newShares);
        var updated = pos.withShares(pos.shares() + newShares, newAvgCost);
        updated.markPrice(price, snapshot.isSuspended(pos.code()));
        updated.resetReduced(reduced - newShares);
        holdings.put(pos.code(), updated);
        cash -= (invest + fee);
        todayFees += fee;
        todayOrders.add(new Adjust(pos.code(), AdjustType.BUY_BACK, 0, reason));
        todayFills.add(new Fill(signalDate, snapshot.date(), orderId,
            fillTime.at(), fillTime.source(), pos.code(), pos.name(),
            FillType.BUY_BACK, newShares, price, invest, fee, reason));
        LOG.info("  回补 {}({}) +{}股 @{} 投入{} 费{} 剩现金{} [{}]",
            pos.code(), pos.name(), Math.round(newShares), BacktestMetrics.round2(price), BacktestMetrics.round2(invest), BacktestMetrics.round2(fee), BacktestMetrics.round2(cash), reason);
    }

    /** 金字塔加仓 — 按手数买入并摊薄成本, 保留峰值价格用于移动止盈。 */
    private void pyramidAdd(Position pos, int lots, MarketSnapshot snapshot,
                             BacktestConfig config, Map<String, Double> fillPrices,
                             String reason, LocalDate signalDate, String orderId,
                             MarketDataAccess.FillTime fillTime) {
        double price = priceFor(pos.code(), snapshot, fillPrices);
        if (price <= 0) return;
        if (!broker.isBuyableAt(pos.code(), price, snapshot)) return;
        // 单票上限约束: 加仓后市值不超过 singleMaxPct × 组合净值
        double maxValue = nav() * singleMaxPct;
        int maxLots = (int) Math.floor((maxValue - pos.marketValue()) / price / 100);
        lots = Math.min(lots, maxLots);
        lots = Math.min(lots, (int) Math.floor(
            participationCapShares(pos.code(), snapshot) / 100.0));
        if (lots <= 0) return;
        double invest = lots * 100.0 * price;
        double fee = broker.buyFee(invest, snapshot.date());
        if (invest + fee > availableForBuys()) return;

        double newShares = lots * 100.0;
        double newAvgCost = (pos.avgCost() * pos.shares() + price * newShares)
            / (pos.shares() + newShares);
        var updated = pos.withShares(pos.shares() + newShares, newAvgCost);
        updated.markPrice(price, snapshot.isSuspended(pos.code()));
        updated.bumpAddCount();
        holdings.put(pos.code(), updated);
        cash -= (invest + fee);
        todayFees += fee;
        lastAddDate.put(pos.code(), snapshot.date());
        lastAddLots.put(pos.code(), lots);
        // 保留原始 reason（越跌越买/盈利加仓），不覆盖策略语义
        todayOrders.add(new Adjust(pos.code(), AdjustType.ADD, 1.0,
            reason != null && !reason.isBlank() ? reason : String.format("盈利加仓 +%d手", lots)));
        todayFills.add(new Fill(signalDate, snapshot.date(), orderId,
            fillTime.at(), fillTime.source(), pos.code(), pos.name(),
            FillType.ADD, newShares, price, invest, fee, reason));
        LOG.info("  加仓 {}({}) +{}股 @{} 追加{} 费{} 剩现金{} [{} {}/{}]",
            pos.code(), pos.name(), Math.round(newShares), BacktestMetrics.round2(price), BacktestMetrics.round2(invest), BacktestMetrics.round2(fee), BacktestMetrics.round2(cash),
            reason != null ? reason : "加仓",
            updated.addCount(), pyramid.addMax());
    }

}
