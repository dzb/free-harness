package com.jujin.harness.backtest.execution;

import com.jujin.harness.market.Market;
import java.time.LocalDate;
import java.util.function.Function;
import java.util.List;
import java.util.Map;

/**
 * 某一交易日的市场全貌 — 策略信号层的唯一数据输入。
 * <p>价格延迟加载：先在预加载的 prices map 中找，再到 fallback 中找。
 */
public record MarketSnapshot(
    LocalDate             date,
    Market                market,
    Map<String, Double>   prices,             // code → 收盘价 (预加载池)
    Map<String, Double>   sectorHeat,         // 板块名 → 热度系数
    Map<String, Boolean>  suspensions,        // code → 是否停牌
    double                benchmarkChange,    // 基准当日涨跌幅
    double                benchmarkVolatility20d, // 基准20日波动率
    double                timingScore,        // 市场择时分 [0,100]
    double                benchmarkDrawdown60d, // 基准60日回撤深度 (用于 CONTRARIAN)
    int                   trendRegime,       // 2=BULL(价>200MA+60MA↑) 1=CHOP 0=BEAR
    MarketDataAccess      fallback,           // 延迟加载fallback（null则无）
    Function<String, List<String>> tagResolver, // code→概念标签
    int                   benchmarkMonthlyPhase // 基准月K大趋势: 0=WAIT(月K<5月均线且5月均线下行) 1=PROBE(拐头企稳) 2=FULL(站上5月均线且均线上行)
) {

    /** 月K大趋势 — 空仓态: 底部区域未确认，只观察等拐头。 */
    public static final int PHASE_WAIT = 0;
    /** 月K大趋势 — 试探态: 5月均线走平/拐头，底仓试探。 */
    public static final int PHASE_PROBE = 1;
    /** 月K大趋势 — 确认态: 站上5月均线且向上，正常建仓/补仓。 */
    public static final int PHASE_FULL = 2;

    /** 兼容 11 参构造 — 未提供月K数据时默认确认态(不限制)。 */
    public MarketSnapshot(LocalDate date, Market market, Map<String, Double> prices,
                          Map<String, Double> sectorHeat, Map<String, Boolean> suspensions,
                          double benchmarkChange, double benchmarkVolatility20d,
                          double timingScore, double benchmarkDrawdown60d, int trendRegime,
                          MarketDataAccess fallback,
                          Function<String, List<String>> tagResolver) {
        this(date, market, prices, sectorHeat, suspensions, benchmarkChange,
            benchmarkVolatility20d, timingScore, benchmarkDrawdown60d, trendRegime,
            fallback, tagResolver, PHASE_FULL);
    }

    /** 获取板块热度 — 用内置 tagResolver 匹配当前股票。 */
    public double sectorHeatFor(String code) {
        return sectorHeatFor(code, tagResolver);
    }

    /** 获取价格：优先预加载池，miss 时从 fallback 延迟加载。 */
    public double price(String code) {
        var v = prices.get(code);
        if (v != null) return v;
        if (fallback != null) {
            var p = fallback.closingPrice(code, market, date);
            if (p.isPresent()) {
                prices.put(code, p.getAsDouble());
                return p.getAsDouble();
            }
        }
        return 0.0;
    }

    public boolean isSuspended(String code) {
        var v = suspensions.get(code);
        if (v != null) return v;
        // 未预加载 code：有 fallback 时按精确当日 bar 判定（无未来泄漏）；无 fallback 保持旧默认 false
        return fallback != null && !fallback.hasBarOn(code, market, date);
    }

    /** 飞刀判定 — 委托 fallback(默认不拦)。艾古量价: 价跌量增=下跌中继, 价跌量缩=吸筹。 */
    public boolean isKnifeFalling(String code) {
        return fallback != null && fallback.isKnifeFalling(code, market, date);
    }

    /** 出货日判定 — 委托 fallback(默认不拦)。艾古"分时一票否决"的日线代理。 */
    public boolean isTrapDay(String code) {
        return fallback != null && fallback.isTrapDay(code, market, date);
    }

    /** 获取给定股票的板块热度。tagResolver 提供 code→概念标签 的映射。 */
    public double sectorHeatFor(String code, Function<String, List<String>> tagResolver) {
        if (sectorHeat.isEmpty() || tagResolver == null) return 0;
        var tags = tagResolver.apply(code);
        if (tags == null || tags.isEmpty()) return 0;
        double best = 0;
        for (String tag : tags) {
            for (var e : sectorHeat.entrySet()) {
                if (e.getKey().contains(tag) || tag.contains(e.getKey())) {
                    double v = e.getValue();
                    if (Math.abs(v) > Math.abs(best)) best = v;
                }
            }
        }
        return Math.max(-1, Math.min(1, best));
    }
}
