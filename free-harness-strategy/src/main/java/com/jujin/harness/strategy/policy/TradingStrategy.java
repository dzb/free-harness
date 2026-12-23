package com.jujin.harness.strategy.policy;

import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.strategy.StockFactors;
import com.jujin.harness.strategy.StockScore;
import java.time.LocalDate;
import java.util.List;


/**
 * 交易策略接口 — 各投资风格实现自己的入场/出场/加减仓逻辑。
 *
 * <p>每个交易日被 ScoringSignalProvider 调用一次，
 * 输入评分层的全量排名 + 当前持仓 + 市场数据，输出操作指令列表。
 *
 * <p>能力位(capability): 策略通过默认方法声明自身的评分/风控行为,
 * 宿主无需 switch 具体策略类即可驱动差异。
 */
public interface TradingStrategy {

    /** 策略规范 ID (canonical): momentum / value / garp。 */
    String strategyId();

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

    // ═══════════════════════════════════════════════════════════════
    // 能力位 — 评分层/风控层按策略能力驱动差异, 默认值 = 动量行为
    // ═══════════════════════════════════════════════════════════════

    /** 逆击回补开关 — 减半观察仓出现多头逆击信号时买回减掉仓位。 */
    default boolean counterStrikeBuyBack() { return true; }

    /**
     * 因子级选股门禁（默认放行）— 在质量门禁之后、评分之前执行。
     *
     * <p>用于"这一策略的标的长什么样"这类**资产类别**约束：例如价值策略只接受
     * 真正低估、有分红、且不是高估值故事的标的。质量门禁（ROE/杠杆/现金流）看的是
     * 财务健康，这一层看的是**估值类型**，二者不能互相顶替。
     */
    default boolean factorsPass(com.jujin.harness.strategy.StockFactors factors) { return true; }

    /** 周K趋势确认开关 — 盈利持仓周K跌破5周均线时清剩余。 */
    default boolean weeklyTrendConfirm() { return false; }

    /** 排除北交所(BSE) — 价值池独有。 */
    default boolean excludeBse() { return false; }

    /** 行业内 PE/PB 标准化 — 价值池独有。 */
    default boolean applyIndustryNormalization() { return false; }

    /** 评分刷新间隔(交易日)。 */
    default int scoreRefreshInterval() { return 5; }

    /** 基本面保守可见延迟(天)。 */
    default int publishLagDays() { return 90; }

    /** 基本面门禁 — 全量入池前的质量/规模筛选。 */
    default boolean gatesPass(List<String> fundLines) { return true; }

    /**
     * 策略综合分。排序口径的唯一权威是策略对应的 {@link com.jujin.harness.strategy.ScoringProfile}；
     * 内置策略委派其 profile，新的策略实现不得让这里返回与 profile 不一致的分数。
     */
    double score(StockFactors factors);

    /**
     * 因子级门禁的拒绝原因（用于诊断统计）；null = 该策略不提供细分原因。
     * 只有 factorsPass=false 时才调用；默认不把任何 profile 拒绝原因冒充给新策略。
     */
    default java.util.function.Function<StockFactors, com.jujin.harness.strategy.GateRules.ValueClassReject>
            valueClassRejectReason() { return null; }

    /**
     * 质量门需要读取的基本面季度数。默认 16；momentum 的 gate 只看最近两期，
     * 应覆盖为 2，避免为不使用的新旧季报做无谓读取/格式化。
     */
    default int qualityGateHistoryQuarters() { return 16; }

    /**
     * FactorPanel 快照里的门禁判定能力；null = panel 没有表达该策略的 gatesPass，
     * 调用方必须回退冷路径逐股计算，不能拿另一种 profile 的 gate 冒充。
     * 内置策略覆盖本方法保持面板快路径；新策略默认保守走冷路径。
     */
    default java.util.function.Predicate<com.jujin.harness.strategy.FactorPanel.Row>
            panelGate() { return null; }
}
