package com.jujin.agent.backtest;

import com.jujin.agent.data.Market;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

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
    Function<String, List<String>> tagResolver  // code→概念标签
) {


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
        return suspensions.getOrDefault(code, false);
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
