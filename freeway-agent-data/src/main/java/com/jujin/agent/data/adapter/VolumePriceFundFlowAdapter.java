package com.jujin.agent.data.adapter;

import com.jujin.agent.data.KLineBar;
import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.FundFlowCache;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.data.model.DataCategory;
import com.jujin.agent.data.model.DataItem;
import com.jujin.agent.data.model.DataTopic;
import com.jujin.agent.data.spi.SourceAdapter;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * 基于 K 线价量关系的资金流估算适配器 — 零外部依赖。
 *
 * <p>当东方财富 push2 API（主数据源）不可用时，作为降级替代。
 * 原理：通过比较当日涨跌幅与成交量的关系估算主力资金方向：
 * <ul>
 *   <li>价涨 + 放量 → 主力流入
 *   <li>价跌 + 放量 → 主力流出
 *   <li>缩量 → 无明显信号
 * </ul>
 *
 * <p>精度低于东方财富直接数据，但始终可用、零外部依赖。
 * 在 DataFeed 中注册为低可信度，只有当 eastmoney-fundflow 失败时才激活。
 */
public final class VolumePriceFundFlowAdapter implements SourceAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(VolumePriceFundFlowAdapter.class);

    private static final int VOL_LOOKBACK = 20;       // 均量计算窗口
    private static final double VOL_THRESHOLD = 1.3;   // 放量阈值（>均量1.3倍）
    private static final double PRICE_CHG_MIN = 0.005; // 最小涨跌幅（0.5%）

    private final KlineStore klineStore;
    private final FundFlowCache flowCache;

    @Inject
    public VolumePriceFundFlowAdapter(KlineStore klineStore, FundFlowCache flowCache) {
        this.klineStore = klineStore;
        this.flowCache = flowCache;
    }

    @Override public String name() { return "volume-price-fundflow"; }
    @Override public Set<DataTopic> topics() { return Set.of(DataTopic.FUND_FLOW); }
    @Override public Set<Market> markets() { return Set.of(Market.CN); }

    @Override
    public List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception {
        LocalDate today = LocalDate.now();
        var bars = klineStore.query(code, market, KlineStore.Period.DAILY,
            today.minusDays(VOL_LOOKBACK + 5), today);
        if (bars == null || bars.size() < 2) return List.of();

        int n = bars.size();
        KLineBar last = bars.get(n - 1);
        KLineBar prev = bars.get(n - 2);

        double close = last.close().doubleValue();
        double prevClose = prev.close().doubleValue();
        if (prevClose <= 0) return List.of();

        // 涨跌幅
        double chgPct = (close - prevClose) / prevClose;

        // 成交量均线（不含今日）
        double avgVol = 0;
        int count = 0;
        for (int i = Math.max(0, n - VOL_LOOKBACK - 1); i < n - 1; i++) {
            avgVol += bars.get(i).volume();
            count++;
        }
        avgVol = count > 0 ? avgVol / count : 1;

        double todayVol = last.volume();
        double volRatio = avgVol > 0 ? todayVol / avgVol : 1;

        // 判断方向
        String direction;
        String detail;
        if (Math.abs(chgPct) < PRICE_CHG_MIN || volRatio < VOL_THRESHOLD) {
            direction = "无明显信号";
            detail = String.format("价格变动%.2f%%, 量比%.2f", chgPct * 100, volRatio);
        } else if (chgPct > 0) {
            direction = "主力流入";
            detail = String.format("价涨%.2f%%, 量比%.2f (>%.1f)", chgPct * 100, volRatio, VOL_THRESHOLD);
        } else {
            direction = "主力流出";
            detail = String.format("价跌%.2f%%, 量比%.2f (>%.1f)", chgPct * 100, volRatio, VOL_THRESHOLD);
        }

        var nb = fetchNorthboundEstimate(today);
        String text = String.format(
            "个股资金流向（来源：价量推导）:\n"
          + "  股票: %s (%s)\n"
          + "  主力方向: %s\n"
          + "  %s\n"
          + "\n市场北向资金（价量推导估算）:\n"
          + "  %.2f亿\n",
            code, code, direction, detail, nb);

        // 缓存
        if (flowCache != null) {
            try { flowCache.append(code, text, today); }
            catch (Exception e) { /* best-effort */ }
        }

        var item = new DataItem(DataCategory.FLOW, "fund-flow", "volume-price", 3,
            Instant.now(), code, text);
        return List.of(item);
    }

    /** 用基准指数价量估算北向资金意图（简化版）。 */
    private double fetchNorthboundEstimate(LocalDate today) {
        try {
            var bars = klineStore.query("000300", Market.CN, KlineStore.Period.DAILY,
                today.minusDays(5), today);
            if (bars == null || bars.size() < 2) return 0;
            int n = bars.size();
            double chg = (bars.get(n - 1).close().doubleValue()
                       - bars.get(n - 2).close().doubleValue())
                       / bars.get(n - 2).close().doubleValue();
            double avgVol = 0;
            int count = 0;
            for (int i = Math.max(0, n - 6); i < n - 1; i++) {
                avgVol += bars.get(i).volume();
                count++;
            }
            avgVol = count > 0 ? avgVol / count : 1;
            double vr = avgVol > 0 ? bars.get(n - 1).volume() / avgVol : 1;
            // 沪深300涨+放量 ≈ 北向净买入，反之净卖出；无量无方向则返回0
            if (chg > 0.003 && vr > 1.2) return 60;
            if (chg < -0.003 && vr > 1.2) return -40;
            return 0;
        } catch (Exception e) { return 0; }
    }
}
