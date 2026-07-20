package com.jujin.agent.backtest.trade;

/**
 * 入场模式 — 决定每次建仓的比例。
 */
public enum EntryMode {
    FULL("全仓"),       // 全额买入（动量型默认）
    HALF("半仓"),       // 买入可用资金 50%
    QUARTER("四分之一"), // 买入可用资金 25%
    SCALING("分批");     // 分批建仓（价值型默认）

    public final String label;
    EntryMode(String label) { this.label = label; }
}
