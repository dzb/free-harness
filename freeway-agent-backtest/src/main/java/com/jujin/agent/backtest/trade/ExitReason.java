package com.jujin.agent.backtest.trade;

/**
 * 出场原因 — 为什么卖。
 */
public enum ExitReason {
    STOP_LOSS("止损"),
    TAKE_PROFIT("止盈"),
    TIME_STOP("时间止-持仓到期"),
    SIGNAL_REVERSAL("信号反转"),
    RANK_DECLINE("排名下降"),
    MANUAL("手动");

    public final String label;
    ExitReason(String label) { this.label = label; }
}
