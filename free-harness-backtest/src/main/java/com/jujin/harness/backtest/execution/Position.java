package com.jujin.harness.backtest.execution;

import java.time.LocalDate;

/**
 * 持仓记录 — 由 BacktestPortfolio 管理，策略只读。
 */
public final class Position {

    private final String code;
    private final String name;
    private final String strategyId;
    private final double shares;
    private final double avgCost;
    private final LocalDate entryDate;
    private final LocalDate availableDate;    // T+1 最早可卖出日
    private double currentPrice;
    private boolean suspended;
    private double peakScore;                  // 入场时的策略综合分（最高记录）
    private int addCount;                      // 加仓累计次数
    private final double initialShares;        // 初始底仓(监测)股数, 加仓时不变
    private final double monitoringCost;        // 初始底仓入场均价, 加仓时不变
    private double peakPrice;                   // 持仓期最高收盘价(移动止盈基准)
    private double trailingReducedShares;       // 回撤减半累计卖出的股数(逆击回补基准)

    public Position(String code, String name, String strategyId,
             double shares, double avgCost, LocalDate entryDate,
             LocalDate availableDate, double currentPrice) {
        this(code, name, strategyId, shares, avgCost, entryDate, availableDate, currentPrice, shares, avgCost);
    }

    public Position(String code, String name, String strategyId,
             double shares, double avgCost, LocalDate entryDate,
             LocalDate availableDate, double currentPrice,
             double initialShares) {
        this(code, name, strategyId, shares, avgCost, entryDate, availableDate, currentPrice, initialShares, avgCost);
    }

    public Position(String code, String name, String strategyId,
             double shares, double avgCost, LocalDate entryDate,
             LocalDate availableDate, double currentPrice,
             double initialShares, double monitoringCost) {
        this(code, name, strategyId, shares, avgCost, entryDate, availableDate,
            currentPrice, initialShares, monitoringCost, currentPrice);
    }

    public Position(String code, String name, String strategyId,
             double shares, double avgCost, LocalDate entryDate,
             LocalDate availableDate, double currentPrice,
             double initialShares, double monitoringCost, double peakPrice) {
        this.code = code;
        this.name = name;
        this.strategyId = strategyId;
        this.shares = shares;
        this.avgCost = avgCost;
        this.entryDate = entryDate;
        this.availableDate = availableDate;
        this.currentPrice = currentPrice;
        this.suspended = false;
        this.peakScore = 0;
        this.initialShares = initialShares > 0 ? initialShares : shares;
        this.monitoringCost = monitoringCost > 0 ? monitoringCost : avgCost;
        this.peakPrice = peakPrice > 0 ? peakPrice : currentPrice;
    }

    /**
     * 公司行动后的持仓副本：股数/成本与初始股数、监测成本、峰值价格同步缩放；
     * 加仓次数、减仓回补股数和评分峰值必须保留。
     */
    public Position withCorporateAction(double newShares, double newAvgCost,
                                        double newInitialShares, double newMonitoringCost,
                                        double newPeakPrice, double newTrailingReducedShares) {
        var p = new Position(code, name, strategyId, newShares, newAvgCost,
            entryDate, availableDate, currentPrice, newInitialShares, newMonitoringCost,
            newPeakPrice);
        p.peakScore = this.peakScore;
        p.addCount = this.addCount;
        p.trailingReducedShares = newTrailingReducedShares;
        p.suspended = this.suspended;
        return p;
    }

    /**
     * 加减仓后的持仓副本：只改股数与均价，保留峰值、加仓次数、评分和已减股数。
     * 旧实现每次 new Position 都会把 addCount/trailingReducedShares 归零。
     */
    public Position withShares(double newShares, double newAvgCost) {
        var p = new Position(code, name, strategyId, newShares, newAvgCost,
            entryDate, availableDate, currentPrice, initialShares, monitoringCost, peakPrice);
        p.peakScore = this.peakScore;
        p.addCount = this.addCount;
        p.trailingReducedShares = this.trailingReducedShares;
        p.suspended = this.suspended;
        return p;
    }

    /** 每日按市价重估调用 */
    public void markPrice(double price, boolean isSuspended) {
        this.currentPrice = price;
        this.suspended = isSuspended;
        if (price > this.peakPrice) this.peakPrice = price;
    }

    /**
     * 不可变快照 — 供 DailyRecord 保存当日状态。
     * 回测引擎随后会继续重估原持仓实例，历史记录必须持有独立副本，
     * 否则所有日期的持仓价格都会被最后一次重估覆盖。
     */
    public Position snapshot() {
        var p = new Position(code, name, strategyId, shares, avgCost,
            entryDate, availableDate, currentPrice, initialShares, monitoringCost, peakPrice);
        if (peakScore > 0) p.updatePeakScore(peakScore);
        for (int i = 0; i < addCount; i++) p.bumpAddCount();
        if (trailingReducedShares > 0) p.recordReduced(trailingReducedShares);
        if (suspended) p.markPrice(currentPrice, true);
        return p;
    }

    /** 记录当前评分，用于评分反转判断 */
    void updatePeakScore(double score) {
        if (score > this.peakScore) this.peakScore = score;
    }

    /** 累加越跌越买次数。 */
    public void bumpAddCount() { this.addCount++; }

    /** 记录回撤减半卖出的股数(用于逆击回补)。 */
    public void recordReduced(double shares) { this.trailingReducedShares += shares; }

    /** 回补后重设剩余待回补股数。 */
    public void resetReduced(double shares) { this.trailingReducedShares = Math.max(0, shares); }

    /** 越跌越买次数。 */
    public int addCount() { return addCount; }

    /** 回撤减半累计卖出股数 — 逆击回补基准。 */
    public double trailingReducedShares() { return trailingReducedShares; }

    /** 初始底仓(监测)股数。加仓时不变，用于三档加仓计算。 */
    public double initialShares() { return initialShares; }

    /** 初始底仓入场均价。加仓时不变，用于三档加仓计算。 */
    public double monitoringCost() { return monitoringCost; }

    // ── 只读访问 ───────────────────────────────

    public String code() { return code; }
    public String name() { return name; }
    public String strategyId() { return strategyId; }
    public double shares() { return shares; }
    public double avgCost() { return avgCost; }
    public LocalDate entryDate() { return entryDate; }
    public LocalDate availableDate() { return availableDate; }
    public double currentPrice() { return currentPrice; }
    public boolean isSuspended() { return suspended; }
    /** 持仓期最高收盘价 — 移动止盈基准。 */
    public double peakPrice() { return peakPrice; }

    /** 持仓天数 */
    public int holdingDays(LocalDate now) {
        return (int) java.time.temporal.ChronoUnit.DAYS.between(entryDate, now);
    }

    /** 当日浮盈 */
    public double pnl() {
        return (currentPrice - avgCost) * shares;
    }

    /** 浮盈比例 */
    public double returnPct() {
        return avgCost > 0 ? (currentPrice - avgCost) / avgCost : 0;
    }

    /** 当前市值 */
    public double marketValue() {
        return currentPrice * shares;
    }
}
