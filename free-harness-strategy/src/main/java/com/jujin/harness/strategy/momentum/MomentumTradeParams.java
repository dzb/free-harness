package com.jujin.harness.strategy.momentum;
import com.jujin.harness.strategy.policy.TradingStrategy;

import com.jujin.harness.backtest.portfolio.BacktestPortfolio;

/**
 * 动量交易参数 — 出场(双确认) + 仓位 + 去弱留强。
 *
 * <p>三个参数支持 {@code -D} 覆盖，便于不改代码做参数实验：
 * {@code momentum.entryWeightPct} / {@code momentum.entryGate} / {@code momentum.singleMaxPct}。
 * 走系统属性而非 query 参数，是因为 {@code TradingStrategy} 在 descriptor 阶段就已构造，
 * 请求级参数无处注入；而死参数（CLI 发得出去、后端从不读）比不可调更糟。
 */
public record MomentumTradeParams(
    int     holdCount,          // 实际持仓数
    double  singleMaxPct,       // 单票目标上限% (镜像 RiskProfile.maxPositionPct)
    double  cashBufferPct,      // 账户级机动现金缓冲%
    double  signalFloor,        // 个股信号反转(动量分跌破)
    double  trailingDrawdown,   // 盈利持仓峰值回撤阈值(双确认出场)
    int     weakCutCount,       // 去弱留强: 每轮砍掉最弱的几只
    int     minHoldingTradingDays,  // 最短持有交易日(期内不评估出场)
    int     confirmTradingDays, // 进场确认期(交易日): 首仓→观察→补满
    double  entryGate,          // 通用入场门控(动量分阈值)
    boolean noHardStop,         // 无硬止损
    double  stopLoss,           // 价格硬止损
    double  entryWeightPct,     // 单票首仓目标占组合净值% (0 = 退回 1 手底仓)
    int     rebalanceEveryDays  // 信号类出场评估间隔(交易日); 1=每日(现状), 越大频率越低
) {
    public static MomentumTradeParams defaults() {
        return new MomentumTradeParams(5, 100, 0, 35, 0.20, 1, 0, 3, 58, false, 0.10);
    }

    /**
     * 11 参兼容构造 — {@code entryWeightPct}=15%(= 单票 15% × 持仓 5 只 ≈ 75% 仓位),
     * {@code rebalanceEveryDays}=1(维持每日评估, 行为与旧版一致)。
     *
     * <p>此前动量是三个策略里唯一不设 {@code targetLots} 的：入场只发 100 股，
     * 靠 {@code baseLots=1} 的最小底仓 + 盈利后加仓，中位总仓位仅 17.5%。
     */
    public MomentumTradeParams(int holdCount, double singleMaxPct, double cashBufferPct,
                                double signalFloor, double trailingDrawdown, int weakCutCount,
                                int minHoldingTradingDays, int confirmTradingDays,
                                double entryGate, boolean noHardStop, double stopLoss) {
        this(holdCount, singleMaxPct, cashBufferPct, signalFloor, trailingDrawdown, weakCutCount,
             minHoldingTradingDays, confirmTradingDays, entryGate, noHardStop, stopLoss, 15.0, 1);
    }

    /** {@code -D} 覆盖的入场门槛。 */
    @Override
    public double entryGate() {
        return override("momentum.entryGate", entryGate);
    }

    /** {@code -D} 覆盖的单票上限%。 */
    @Override
    public double singleMaxPct() {
        return override("momentum.singleMaxPct", singleMaxPct);
    }

    /** {@code -D} 覆盖的单票首仓占净值比例%。 */
    @Override
    public double entryWeightPct() {
        return override("momentum.entryWeightPct", entryWeightPct);
    }

    /**
     * {@code -D} 覆盖的信号评估间隔(交易日),下限 1。
     *
     * <p>交易频率的直接旋钮: 信号类出场(个股反转/峰值回撤/去弱留强)只在每 N 个交易日评估一次,
     * 盘中日频评分抖动不再逐日触发调仓。风险类出场(熊市空仓/硬止损)不受影响, 仍逐日执行 ——
     * 降频不应以放弃风控为代价。
     */
    @Override
    public int rebalanceEveryDays() {
        return Math.max(1, (int) override("momentum.rebalanceEveryDays", rebalanceEveryDays));
    }

    /**
     * {@code -D} 覆盖的最短持有交易日,下限 0。
     *
     * <p>与 {@link #rebalanceEveryDays()} 配合才是完整的"持股 N 周"：前者保证不到 N 日不卖，
     * 后者保证只在周期边界评估卖出。只设其一时第 N+1 天起仍可随时卖，不构成周期。
     * 两者都只约束信号类出场，风险类出场(熊市空仓)不受影响。
     */
    @Override
    public int minHoldingTradingDays() {
        return Math.max(0, (int) override("momentum.minHoldingTradingDays", minHoldingTradingDays));
    }

    /**
     * {@code -D} 覆盖的目标持仓数,下限 1。
     *
     * <p>注意: {@code POST /api/backtest/run?topN=} 对本策略无效——handler 从不读该参数,
     * 持仓数只来自这里。CLI 的 {@code --topN} 同样不生效(与 timing5/3/1 同类死参数)。
     */
    @Override
    public int holdCount() {
        return Math.max(1, (int) override("momentum.holdCount", holdCount));
    }

    /** -D 覆盖;未设置或非法时回退默认值。 */
    private static double override(String key, double fallback) {
        String v = System.getProperty(key);
        if (v == null || v.isBlank()) return fallback;
        try {
            return Double.parseDouble(v.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** 组合级金字塔风控 — 动量: 盈利加仓, 峰值回撤双确认出场。 */
    public BacktestPortfolio.PyramidParams pyramid() {
        return new BacktestPortfolio.PyramidParams(1, 0.05, 1, 4, 0.001,
            noHardStop() ? 1.0 : stopLoss(), 0.20, 0.20, 0.10);
    }
}