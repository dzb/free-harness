package com.jujin.harness.strategy.policy;

import com.jujin.harness.backtest.execution.MarketSnapshot;
import com.jujin.harness.backtest.execution.Position;
import com.jujin.harness.backtest.execution.ExitReason;
import com.jujin.harness.backtest.execution.Order;
import com.jujin.harness.strategy.StockScore;
import java.time.LocalDate;
import java.util.function.Function;
import java.util.Optional;


/**
 * 出场规则 — 策略持有规则列表，每日对每个持仓逐条评估。
 *
 * <p>每条规则输入持仓状态和当日评分，返回 Optional&lt;Exit&gt;。
 * 空表示该规则不触发，有值表示该持仓应离场。
 *
 * <p>灵感来自 Backtrader 的 Observer/Analyzer 可组合模式。
 */
public interface ExitRule {

    /**
     * 检查该持仓是否应离场。
     *
     * @param pos     当前持仓
     * @param score   该股票当日评分（可能为 empty）
     * @param snapshot 当日市场快照
     * @param date    当日日期
     * @return 若触发出场，返回 Exit 订单；否则 empty
     */
    Optional<Order.Exit> check(Position pos, Optional<StockScore> score,
                                MarketSnapshot snapshot, LocalDate date);

    /** 止损规则 — 持仓亏损超过阈值即离场。 */
    record StopLoss(double pct) implements ExitRule {
        public Optional<Order.Exit> check(Position pos, Optional<StockScore> score,
                                           MarketSnapshot snapshot, LocalDate date) {
            if (pos.returnPct() <= -pct) {
                return Optional.of(new Order.Exit(pos.code(), ExitReason.STOP_LOSS,
                    String.format("止损 %.0f%%", pos.returnPct() * 100)));
            }
            return Optional.empty();
        }
    }

    /** 止盈规则 — 持仓收益超过阈值即离场。 */
    record TakeProfit(double pct) implements ExitRule {
        public Optional<Order.Exit> check(Position pos, Optional<StockScore> score,
                                           MarketSnapshot snapshot, LocalDate date) {
            if (pos.returnPct() >= pct) {
                return Optional.of(new Order.Exit(pos.code(), ExitReason.TAKE_PROFIT,
                    String.format("止盈 +%.0f%%", pos.returnPct() * 100)));
            }
            return Optional.empty();
        }
    }

    /**
     * 双确认回撤止盈 — 盈利持仓从峰值回撤超过阈值 <em>且</em> 策略评分跌破底线才离场。
     * 只有价格信号(回撤)而没有评分确认时不动作, 避免主升浪洗盘被误杀。
     */
    record TrailingStop(double drawdownPct, double scoreFloor,
                        Function<StockScore, Double> scoreFn) implements ExitRule {
        public TrailingStop(double drawdownPct, double scoreFloor) {
            this(drawdownPct, scoreFloor, s -> Math.max(Math.max(s.momentumScore(), s.valueScore()), s.garpScore()));
        }

        public Optional<Order.Exit> check(Position pos, Optional<StockScore> score,
                                           MarketSnapshot snapshot, LocalDate date) {
            if (score.isEmpty()) return Optional.empty();
            if (pos.peakPrice() <= pos.avgCost()) return Optional.empty(); // 仅盈利盘
            double price = snapshot.price(pos.code());
            if (price <= 0) return Optional.empty();
            double dd = price / pos.peakPrice() - 1;
            double s = scoreFn.apply(score.get());
            if (dd <= -drawdownPct && s < scoreFloor) {
                return Optional.of(new Order.Exit(pos.code(), ExitReason.TAKE_PROFIT,
                    String.format("回撤%.0f%%+动量%.0f<%.0f", dd * 100, s, scoreFloor)));
            }
            return Optional.empty();
        }
    }

    /**
     * 信号反转规则 — 本策略评分跌破底线即离场。
     * 必须使用策略自己的评分口径（动量分/价值分/GARP分），
     * 否则其他风格的高分会错误地阻止出场。
     */
    record SignalReversal(double floor, Function<StockScore, Double> scoreFn) implements ExitRule {
        public SignalReversal(double floor) {
            this(floor, s -> Math.max(Math.max(s.momentumScore(), s.valueScore()), s.garpScore()));
        }

        public Optional<Order.Exit> check(Position pos, Optional<StockScore> score,
                                           MarketSnapshot snapshot, LocalDate date) {
            if (score.isEmpty()) return Optional.empty();
            double s = scoreFn.apply(score.get());
            if (s < floor) {
                return Optional.of(new Order.Exit(pos.code(), ExitReason.SIGNAL_REVERSAL,
                    String.format("信号反转 %.0f<%.0f", s, floor)));
            }
            return Optional.empty();
        }
    }

    /** 时间止损规则 — 持仓超过天数即离场（GARP用）。 */
    record TimeStop(int calendarDays) implements ExitRule {
        public Optional<Order.Exit> check(Position pos, Optional<StockScore> score,
                                           MarketSnapshot snapshot, LocalDate date) {
            if (pos.holdingDays(date) >= calendarDays) {
                return Optional.of(new Order.Exit(pos.code(), ExitReason.TIME_STOP,
                    "持仓到期 " + pos.holdingDays(date) + "天"));
            }
            return Optional.empty();
        }
    }
}
