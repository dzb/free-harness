package com.jujin.agent.analysis;

import com.jujin.agent.data.Market;

import java.time.LocalDate;
import java.util.Map;

/**
 * 某一交易日的市场全貌 — 策略信号层的唯一数据输入。
 * <p>价格延迟加载：先在预加载的 prices map 中找，再到 fallback 中找。
 */
public record MarketSnapshot(
    LocalDate             date,
    Market                market,
    Map<String, Double>   prices,             // code → 收盘价 (预加载池)
    Map<String, Double>   sectorHeat,         // 板块名 → 热度系数 [0, 1]
    Map<String, Boolean>  suspensions,        // code → 是否停牌
    double                benchmarkChange,    // 基准当日涨跌幅
    double                benchmarkVolatility20d, // 基准20日波动率
    double                timingScore,        // 市场择时分 [0,100]
    MarketDataAccess      fallback            // 延迟加载fallback（null则无）
) {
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
}
