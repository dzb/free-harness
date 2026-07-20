package com.jujin.agent.backtest.trade;

import com.jujin.agent.strategy.StockScore;
import com.jujin.agent.backtest.MarketSnapshot;
import com.jujin.agent.backtest.Position;
import com.jujin.agent.strategy.StrategyDef;

import java.time.LocalDate;
import java.util.List;

/**
 * 交易策略接口 — 各投资风格实现自己的入场/出场/加减仓逻辑。
 *
 * <p>每个交易日被 ScoringSignalProvider 调用一次，
 * 输入评分层的全量排名 + 当前持仓 + 市场数据，输出操作指令列表。
 */
public interface TradingStrategy {

    /** 关联的策略参数定义 */
    StrategyDef definition();

    /**
     * 评估当日市场状况并输出操作指令。
     *
     * @param date           当日
     * @param snapshot       市场全貌
     * @param holdings       当前持仓
     * @param availableCash  可用现金
     * @param todayRanked    当日评分全量排名（按本策略综合分降序）
     * @return 操作指令列表（买入/卖出/调仓）
     */
    List<Order> evaluate(
        LocalDate         date,
        MarketSnapshot    snapshot,
        List<Position>    holdings,
        double            availableCash,
        List<StockScore>  todayRanked
    );
}
