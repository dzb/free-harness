package com.jujin.agent.backtest;

import java.time.LocalDate;

/**
 * 持仓记录 — 由 PortfolioManager 管理，策略只读。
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
    private int addCount;                      // 越跌越买累计次数

    Position(String code, String name, String strategyId,
             double shares, double avgCost, LocalDate entryDate,
             LocalDate availableDate, double currentPrice) {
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
    }

    /** 每日按市价重估调用 */
    void markPrice(double price, boolean isSuspended) {
        this.currentPrice = price;
        this.suspended = isSuspended;
    }

    /** 记录当前评分，用于评分反转判断 */
    void updatePeakScore(double score) {
        if (score > this.peakScore) this.peakScore = score;
    }

    /** 累加越跌越买次数。 */
    void bumpAddCount() { this.addCount++; }

    /** 越跌越买次数。 */
    public int addCount() { return addCount; }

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
    public double peakScore() { return peakScore; }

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
