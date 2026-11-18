package com.jujin.harness.strategy;

import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.service.UniverseFilter;
import com.jujin.harness.market.StockIdentity;
import com.jujin.freeway.ioc.annotation.Inject;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 全量A股量化评分引擎 — 无 LLM，基于多因子引擎 {@link FactorEngine} 对每只股票打分。
 *
 * <h3>架构（因子共享 · 哲学分立）</h3>
 * <pre>
 *   客观因子层 (FactorEngine, 共享)  →  策略读取层 (ScoringProfile, 带符号因子权重)
 *   PE/PB/ROE/成长/稳定性/动量/52周/量能/量价背离/情绪/资金流/板块/股息率
 *        │
 *        ├─ 价值 : 低估值负权(PE-0.10/PB-0.06/PS-0.04)+ROE/稳定/健康正权, 动量轻度正
 *        ├─ GARP : 成长(EPS+0.20/营收+0.10)+质量+估值小负, 动量轻度正
 *        └─ 动量 : 价格/量能/量价背离/情绪/资金流正权, 估值小幅负权, 反转系0
 * </pre>
 */
public final class BatchScoreEngine {

    private static final Logger LOG = LoggerFactory.getLogger(BatchScoreEngine.class);

    private final StockInfoIndex stockInfoIndex;
    private final FactorEngine factorEngine;
    private final KLineStore klineStore;
    private final FundamentalsStore finDataStore;
    private final com.jujin.harness.market.service.StockInfoEnricher stockInfoEnricher;
    // EMA smoothing: 40% weight on previous score → dampen daily noise
    private final java.util.concurrent.ConcurrentHashMap<String, Double> prevScoreCache = new java.util.concurrent.ConcurrentHashMap<>();
    private static final double SMOOTH_FACTOR = 0.6;

    @Inject
    public BatchScoreEngine(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
                            KLineStore klineStore, FundamentalsStore finDataStore,
                            com.jujin.harness.market.service.StockInfoEnricher stockInfoEnricher) {
        this.stockInfoIndex = stockInfoIndex;
        this.factorEngine = factorEngine;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.stockInfoEnricher = stockInfoEnricher;
    }

    public List<StockScore> scoreAll(int maxStocks, String strategy) {
        return scoreAll(maxStocks, strategy, () -> false);
    }

    /**
     * 可取消评分（审计 F-25）— 全市场 5500+ 只需数分钟，旧实现 DELETE /api/batch
     * 之后仍要等整轮 scoreAll 跑完才见效果。每码检查取消位，取消即带部分结果返回。
     */
    public List<StockScore> scoreAll(int maxStocks, String strategy,
                                     java.util.function.BooleanSupplier cancelled) {
        var all = stockInfoIndex.allCnCodes();
        var def = ScoringProfile.fromId(strategy);
        LOG.info("Scoring {} CN stocks, strategy={}...", all.size(), strategy);

        long start = System.currentTimeMillis();
        var results = new ArrayList<StockScore>(all.size());
        int failed = 0;

        for (String code : all) {
            if (cancelled.getAsBoolean()) {
                LOG.info("Scoring cancelled after {} results", results.size());
                break;
            }
            try {
                var identity = stockInfoIndex.getIdentity(code);
                if (identity == null) continue;
                if (def == ScoringProfile.VALUE
                        && UniverseFilter.isBseCode(code)) continue;
                if (isStStock(identity.name())) continue;
                var asOf = com.jujin.harness.market.TimeUtils.nowCn();
                if (!UniverseFilter.isLiquid(code, asOf, klineStore)) continue;
                var fundLines = finDataStore.queryHistory(code, asOf, 90, 16);
                if (!qualityGateOk(def, fundLines)) continue;
                var score = scoreStock(identity, fundLines);
                if (score != null) results.add(score);
            } catch (Exception e) {
                failed++;
                if (failed <= 5) LOG.debug("Score failed for {}: {}", code, e.getMessage());
            }
        }

        results.sort((a, b) -> Double.compare(b.compositeFor(strategy), a.compositeFor(strategy)));

        if (maxStocks > 0 && results.size() > maxStocks)
            results = new ArrayList<>(results.subList(0, maxStocks));

        long elapsed = System.currentTimeMillis() - start;
        LOG.info("Scored {} stocks ({} failed) in {}ms", results.size(), failed, elapsed);
        return results;
    }

    public List<StockScore> scoreAll(int maxStocks) {
        return scoreAll(maxStocks, "value");
    }

    private static boolean isStStock(String name) {
        if (name == null || name.isBlank()) return true;
        var upper = name.toUpperCase().strip();
        return upper.startsWith("*ST") || upper.startsWith("ST")
            || upper.startsWith("SST") || upper.startsWith("S*ST")
            || upper.startsWith("NST") || upper.contains("退");
    }

    /** 单只股票评分。返回 null 表示数据不足以评分。 */
    public StockScore scoreStock(StockIdentity stock) {
        return scoreStock(stock, null);
    }

    private StockScore scoreStock(StockIdentity stock, List<String> fundLines) {
        // 行业 = 本地口径（peekCache → 地区降级），**零 API**：缓存未命中时不再触发
        // 东财 f127 在线富化 —— 全市场打分对每个缺缓存代码都会走一次 push2（CDN 偶发
        // 慢/超时），实测把整轮 run 拖成数小时并长期占住 HTTP worker；行业在此仅作展示/
        // 集中度元数据，sector heat 无数据时本就 neutral，无因子影响。
        var entry = stockInfoEnricher.peekCache(stock.code());
        String industry = entry != null && !entry.industry().isBlank()
            ? entry.industry()
            : null;
        if (industry == null || industry.isBlank()) {
            var info = stockInfoIndex.getCore(stock);
            industry = info != null && info.area() != null ? info.area() : "";
        }

        StockFactors factors = fundLines != null
            ? factorEngine.compute(stock, com.jujin.harness.market.TimeUtils.nowCn(), fundLines)
            : factorEngine.compute(stock, com.jujin.harness.market.TimeUtils.nowCn());

        if (factors.available() < 3) return null;

        double valueScore    = ScoringProfile.VALUE.score(factors);
        double garpScore     = ScoringProfile.GARP.score(factors);
        double rawMomentum   = ScoringProfile.MOMENTUM.score(factors);
        // EMA smoothing: 60% current + 40% previous → reduce rank churn
        Double prev = prevScoreCache.get(stock.code());
        double momentumScore = prev != null
            ? rawMomentum * (1 - SMOOTH_FACTOR) + prev * SMOOTH_FACTOR
            : rawMomentum;
        prevScoreCache.put(stock.code(), momentumScore);

        double fundamentalScore = mean(factors, Factor.ROE, Factor.GROSS_MARGIN,
            Factor.NET_MARGIN, Factor.STABILITY, Factor.CURRENT_RATIO);
        double techScore       = factors.get(Factor.MOMENTUM);
        double sentimentScore  = factors.get(Factor.SENTIMENT);
        double flowScore       = factors.get(Factor.FLOW);

        double valuationScore = cheapness(factors);
        double aiguScore = ScoringProfile.AIGU.score(factors);
        // 路线图用真实值（缺失才回退混沌 10）—— 右侧加仓/出货门依赖它，写死会静默关闭这些门
        double roadmap = factors.has(Factor.ROADMAP) ? factors.get(Factor.ROADMAP) : 10;

        return new StockScore(
            stock.code(), stock.name(), industry,
            round(techScore), round(fundamentalScore), round(sentimentScore), round(flowScore),
            round(valueScore), round(momentumScore), round(garpScore), round(valuationScore),
            round(roadmap), round(aiguScore));
    }

    private static boolean qualityGateOk(ScoringProfile def, List<String> fundLines) {
        // VALUE 不做规模门控 — 与 ValueStrategy.gatesPass 口径一致(宽候选池)
        // AIGU 与 MOMENTUM 同用宽松动量门禁 — 与 BatchFactorPipeline～ValueStrategy 口径一致
        if (def == ScoringProfile.MOMENTUM || def == ScoringProfile.AIGU)
            return GateService.momentumQualityPass(fundLines);
        return GateService.valueQualityPass(fundLines);
    }

    private static double mean(StockFactors f, Factor... fs) {
        double s = 0;
        for (var x : fs) s += f.get(x);
        return s / fs.length;
    }

    private static double cheapness(StockFactors f) {
        double sum = 0;
        int n = 0;
        if (f.has(Factor.PE)) { sum += 100 - f.get(Factor.PE); n++; }
        if (f.has(Factor.PB)) { sum += 100 - f.get(Factor.PB); n++; }
        return n == 0 ? 50 : sum / n;
    }

    private static double round(double v) {
        return new BigDecimal(v).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }
}
