package com.jujin.harness.market.collector;

import com.jujin.harness.market.DataUtils;

import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.CorporateEventStore;
import com.jujin.harness.market.store.KLineStore;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.client.HiThinkClient;
import com.jujin.freeway.ioc.annotation.Inject;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * V3-D 事件驱动因子维护（详见 {@code docs/data-layer-v3.md} §2.2/§2.3）。
 *
 * <p>因子在数学上是除权链：{@code factor(t) = ∏_{ex_date>t} adj}。维护它真正需要的
 * 输入是「每个除权日的折算比例」（除权事件），而不是整条复权价序列。本服务把
 * 事件（当前源：同花顺官方 corporate-actions，可插拔）写入 {@code corporate_events}，
 * 再用事件法<b>本地重建</b>该股每日因子（raw + 事件即可，零 qfq 行情请求）。
 *
 * <p><b>比值法降级为校验/回填</b>：{@code AdjustmentFactorSyncService.syncFromRatioIfMissing}
 * 仍是缺因子代码的兜底；事件源质量用 {@link #evaluate} 抽样对照（600183 等历史事故
 * 证明 corporate-actions 不完整，评估不达标则事件层只做观测/校准，不作为唯一主源）。
 */
public final class CorporateEventSyncService {

    private static final Logger LOG = LoggerFactory.getLogger(CorporateEventSyncService.class);

    private final HiThinkClient hiThink;
    private final CorporateEventStore eventStore;
    private final AdjustmentFactorSyncService factorSync;
    private final AdjustmentFactorStore factorStore;
    private final KLineStore klineStore;

    @Inject
    public CorporateEventSyncService(HiThinkClient hiThink, CorporateEventStore eventStore,
                                     AdjustmentFactorSyncService factorSync,
                                     AdjustmentFactorStore factorStore, KLineStore klineStore) {
        this.hiThink = hiThink;
        this.eventStore = eventStore;
        this.factorSync = factorSync;
        this.factorStore = factorStore;
        this.klineStore = klineStore;
    }

    /**
     * 单股事件驱动因子维护：hithink corporate-actions → 事件表（幂等）。
     * <b>一致性门控</b>：事件法生成的因子先与当前因子表（比值法，官方口径）对照，
     * 一致（maxDiff≤阈值）才本地重建替换；发散说明事件源不可信，只落事件表观测、
     * 不覆盖已验证因子（600519/600183 等 corporate-actions 系统性失真案例）。
     *
     * @return 重建写入的因子行数；0 = 无事件/数据不足/发散被门控/源不可用
     */
    /** 事件源是否可用（hithink 已配置）。工具据此明确报"未配置"，不把 0 当成功。 */
    public boolean enabled() {
        return hiThink != null && hiThink.enabled();
    }

    public int syncFromHithink(String code) {
        try {
            if (hiThink == null || !hiThink.enabled()) return 0;
            var acts = hiThink.corporateActions(code);
            if (acts.isEmpty()) {
                eventStore.markCoverage(code, Market.CN,
                    CorporateEventStore.CoverageStatus.EMPTY, 0, "hithink", "source returned no events");
                return 0;
            }
            var evs = new ArrayList<CorporateEventStore.CorporateEvent>(acts.size());
            for (var a : acts) {
                evs.add(new CorporateEventStore.CorporateEvent(
                    a.exDate(), bd(a.dividendPerShare()), bd(a.perShareBonus()),
                    BigDecimal.ZERO, BigDecimal.ZERO, "hithink"));
            }
            eventStore.upsertEvents(code, Market.CN, evs);
            eventStore.markCoverage(code, Market.CN,
                CorporateEventStore.CoverageStatus.COVERED, evs.size(), "hithink", "");
            var diff = compareWithCurrent(code, evs);
            double maxDiff = ((Number) diff.get("maxDiffAbs")).doubleValue();
            int compared = ((Number) diff.getOrDefault("comparedDates", 0)).intValue();
            if (compared == 0 || maxDiff > 0.0005) {
                LOG.warn("Event factor sync {}: gated (compared={}, maxDiff={}) — "
                    + "事件源与官方口径发散，仅记录事件不重建", code, compared, maxDiff);
                return 0;
            }
            int n = factorSync.syncFromEvents(code); // 一致性通过 → 事件法本地重建
            LOG.info("Event-driven factor sync {}: {} events -> {} daily factors", code, evs.size(), n);
            return n;
        } catch (Exception e) {
            eventStore.markCoverage(code, Market.CN,
                CorporateEventStore.CoverageStatus.ERROR, 0, "hithink",
                com.jujin.harness.market.DataUtils.errorMessage(e));
            LOG.warn("Event-driven factor sync failed for {}: {}", code, e.getMessage());
            return 0;
        }
    }

    /**
     * 事件源质量评估：事件法生成因子 vs 当前因子表（比值法生成）抽样对照。
     * 返回差异统计，供决定 corporate-actions 是否可作主事件源。
     */
    public Map<String, Object> evaluate(String code) {
        var out = new LinkedHashMap<String, Object>();
        out.put("code", code);
        try {
            if (hiThink == null || !hiThink.enabled()) {
                out.put("error", "hithink disabled"); return out;
            }
            var acts = hiThink.corporateActions(code);
            out.put("sourceEvents", acts.size());
            if (acts.isEmpty()) { out.put("note", "no corporate actions"); return out; }
            var evs = new ArrayList<CorporateEventStore.CorporateEvent>(acts.size());
            for (var a : acts) {
                evs.add(new CorporateEventStore.CorporateEvent(
                    a.exDate(), bd(a.dividendPerShare()), bd(a.perShareBonus()),
                    BigDecimal.ZERO, BigDecimal.ZERO, "hithink"));
            }
            var raw = klineStore.query(code, Market.CN, KLineStore.Period.DAILY,
                DataCollector.klineHistorySince(), com.jujin.harness.market.TimeUtils.nowCn(), KLineStore.ADJUST_NONE);
            var generated = AdjustmentFactorStore.generateFactorsFromEvents(raw, evs);
            out.put("generatedFactors", generated.size());
            out.put("currentFactors", factorStore.factors(code, Market.CN).size());
            out.putAll(compareGenerated(code, generated));
        } catch (Exception e) {
            out.put("error", com.jujin.harness.market.DataUtils.errorMessage(e));
            LOG.warn("Event source evaluate failed for {}: {}", code, e.getMessage());
        }
        return out;
    }

    /** 事件法生成因子 vs 当前因子表（比值法）逐日对照。 */
    private Map<String, Object> compareWithCurrent(String code, List<CorporateEventStore.CorporateEvent> evs) {
        var raw = klineStore.query(code, Market.CN, KLineStore.Period.DAILY,
            DataCollector.klineHistorySince(), com.jujin.harness.market.TimeUtils.nowCn(), KLineStore.ADJUST_NONE);
        return compareGenerated(code, AdjustmentFactorStore.generateFactorsFromEvents(raw, evs));
    }

    /** 事件法生成因子 vs 当前因子表（比值法）逐日对照。 */
    private Map<String, Object> compareGenerated(String code, List<AdjustmentFactorStore.Factor> generated) {
        var out = new HashMap<String, Object>();
        var current = factorStore.factors(code, Market.CN);
        if (current.isEmpty() || generated.isEmpty()) {
            out.put("comparedDates", 0);
            out.put("maxDiffAbs", 0.0);
            out.put("bigDiffDates", 0);
            out.put("verdict", "no-overlap");
            return out;
        }
        var cur = new HashMap<LocalDate, BigDecimal>(current.size() * 2);
        for (var f : current) cur.put(f.tradeDate(), f.factor());
        int compared = 0;
        double maxDiff = 0;
        int bigDiff = 0;
        for (var g : generated) {
            BigDecimal c = cur.get(g.tradeDate());
            if (c == null) continue;
            compared++;
            double diff = Math.abs(g.factor().doubleValue() - c.doubleValue());
            if (diff > maxDiff) maxDiff = diff;
            if (diff > 0.0005) bigDiff++;
        }
        out.put("comparedDates", compared);
        out.put("maxDiffAbs", maxDiff);
        out.put("bigDiffDates", bigDiff);
        out.put("verdict", compared > 0 && bigDiff == 0 ? "consistent"
            : (compared == 0 ? "no-overlap" : "divergent"));
        return out;
    }

    private static BigDecimal bd(Double v) { return DataUtils.bdOrZero(v); }
}
