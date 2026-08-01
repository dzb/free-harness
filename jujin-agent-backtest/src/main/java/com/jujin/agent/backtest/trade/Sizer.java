package com.jujin.agent.backtest.trade;

import com.jujin.agent.backtest.MarketSnapshot;
import com.jujin.agent.strategy.StockScore;

/**
 * 仓位规模器 — 策略表达"买什么"，Sizer 决定"买多少"。
 *
 * <p>灵感来自 Backtrader 的 Sizer 模式：同一策略换 Sizer
 * 即可从等资金分配变为凯利公式，无需改策略代码。
 */
public interface Sizer {

    /**
     * 给定信号和市场状态，确定投入金额。
     *
     * @param signal            该股票的评分
     * @param snapshot          当日市场快照
     * @param availableCash     可用现金
     * @param nav               组合净值
     * @param existingPositions 现有持仓数
     * @return 投入金额（0 = 跳过该股票）
     */
    double size(StockScore signal, MarketSnapshot snapshot,
                double availableCash, double nav, int existingPositions);
}
