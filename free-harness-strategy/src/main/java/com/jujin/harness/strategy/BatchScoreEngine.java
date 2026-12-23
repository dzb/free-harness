package com.jujin.harness.strategy;

import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.store.db.BatchReadPool;
import com.jujin.harness.market.store.db.DbContention;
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
    /**
     * 评分只读库面：<b>私有连接池</b>（2026-11-23 P0）。此前用共享 {@code KLineStore}/
     * {@code FundamentalsStore}，采集持写事务时评分线程每次查询都被 freeway 跨线程守卫
     * 拒绝（实测 12209 次），而下游把拒绝当"无数据"静默跳过 → 结果残缺却报 0 failed。
     */
    private final BatchReadPool readPool;
    private final com.jujin.harness.market.service.StockInfoEnricher stockInfoEnricher;
    private final SectorHeatService sectorHeatService;

    /** 兼容旧 4 参构造（无板块标签依赖时不做同行调整）。 */
    public BatchScoreEngine(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
                            BatchReadPool readPool,
                            com.jujin.harness.market.service.StockInfoEnricher stockInfoEnricher) {
        this(stockInfoIndex, factorEngine, readPool, stockInfoEnricher, null);
    }

    @Inject
    public BatchScoreEngine(StockInfoIndex stockInfoIndex, FactorEngine factorEngine,
                            BatchReadPool readPool,
                            com.jujin.harness.market.service.StockInfoEnricher stockInfoEnricher,
                            SectorHeatService sectorHeatService) {
        this.stockInfoIndex = stockInfoIndex;
        this.factorEngine = factorEngine;
        this.readPool = readPool;
        this.stockInfoEnricher = stockInfoEnricher;
        this.sectorHeatService = sectorHeatService;
    }

    public List<StockScore> scoreAll(int maxStocks, String strategy) {
        return scoreAll(maxStocks, strategy, () -> false);
    }

    /** Compatibility: build policy from the built-in profile; new callers use the policy overload. */
    public List<StockScore> scoreAll(int maxStocks, String strategy,
                                     java.util.function.BooleanSupplier cancelled) {
        return scoreAll(maxStocks, StrategyScoringPolicy.forProfile(ScoringProfile.require(strategy)),
            cancelled);
    }

    /**
     * 可取消评分（审计 F-25）— 全市场 5500+ 只需数分钟，旧实现 DELETE /api/batch
     * 之后仍要等整轮 scoreAll 跑完才见效果。每码检查取消位，取消即带部分结果返回。
     */
    public List<StockScore> scoreAll(int maxStocks, StrategyScoringPolicy policy,
                                     java.util.function.BooleanSupplier cancelled) {
        var all = stockInfoIndex.allCnCodes();
        String strategy = policy.profile().id();
        LOG.info("Scoring {} CN stocks, strategy={}...", all.size(), strategy);

        // 私有池懒建在首次评分时（采集持事务也只会让建池 DDL 等 busy_timeout，不会串）
        var kline = readPool.klineStore();
        var fin = readPool.fundamentalsStore();

        long start = System.currentTimeMillis();
        long rejectedBefore = DbContention.count();
        var results = new ArrayList<StockScore>(all.size());
        var asOf = com.jujin.harness.market.TimeUtils.nowCn();
        int failed = 0;
        // 因 DB 事务竞争被跳过（≠ 数据不足/正常过滤）——这是"结果残缺"的真实影响面
        int dbRejectedStocks = 0;

        for (String code : all) {
            if (cancelled.getAsBoolean()) {
                LOG.info("Scoring cancelled after {} results", results.size());
                break;
            }
            try {
                var identity = stockInfoIndex.getIdentity(code, asOf);
                if (identity == null) continue;
                // 与批量回测面板同口径：VALUE/AIGU 剔除北交所，MOMENTUM/GARP 保留。
                if (policy.excludeBse() && UniverseFilter.isBseCode(code)) continue;
                if (isStStock(identity.name())) continue;
                // 一次取够因子窗口的 K 线，流动性过滤复用同一批（旧实现要查两次）
                var bars = kline.query(code, Market.CN, KLineStore.Period.DAILY,
                    asOf.minusDays(400), asOf, KLineStore.ADJUST_QFQ, asOf);
                if (!UniverseFilter.isLiquid(code, asOf, bars)) continue;
                // 严格版：被拒时抛 DbRejectedException，而不是静默返回空列表被当成"没财报"
                var fundLines = fin.queryHistoryStrict(code, asOf, 90, 16);
                if (!qualityGateOk(policy, fundLines)) continue;
                var score = scoreStock(identity, asOf, bars, fundLines, policy);
                if (score != null) results.add(score);
            } catch (DbContention.DbRejectedException e) {
                // 查询被并发写事务拒 → 单独计数；不再伪装成"未通过流动性/质量门"
                dbRejectedStocks++;
            } catch (KLineStore.AdjustmentMismatchException | KLineStore.FactorCoverageException e) {
                throw e; // PIT 数据错误不得被 per-code skip 吞成空/部分结果
            } catch (Exception e) {
                failed++;
                if (failed <= 5) LOG.debug("Score failed for {}: {}", code, e.getMessage());
            }
        }

        if (policy.applyIndustryNormalization()) {
            results = new ArrayList<>(normalizeValueScores(results,
                code -> sectorHeatService != null
                    ? sectorHeatService.getConceptTags(code, asOf) : List.of()));
        }
        results.sort((a, b) -> Double.compare(b.compositeFor(strategy), a.compositeFor(strategy)));

        if (maxStocks > 0 && results.size() > maxStocks)
            results = new ArrayList<>(results.subList(0, maxStocks));

        long elapsed = System.currentTimeMillis() - start;
        long dbRejectedQueries = DbContention.count() - rejectedBefore;
        LOG.info(summaryLine(results.size(), failed, dbRejectedQueries, dbRejectedStocks, elapsed));
        if (shouldWarn(dbRejectedQueries)) {
            LOG.warn("评分期间有 {} 次查询被数据库事务拒绝（{} 只股票因此跳过），结果可能残缺"
                + "（建议排查并发写入）", dbRejectedQueries, dbRejectedStocks);
        }
        return results;
    }

    /** 与批量回测面板同口径：VALUE/AIGU 剔除北交所，MOMENTUM/GARP 保留。 */
    static boolean excludesBse(ScoringProfile def) {
        return def == ScoringProfile.VALUE || def == ScoringProfile.AIGU;
    }

    /** VALUE 同行估值调整 — 与 BatchFactorPipeline 同口径，供单测直接验证。 */
    static List<StockScore> normalizeValueScores(List<StockScore> scores,
                                                  java.util.function.Function<String, List<String>> tagFn) {
        if (scores == null || scores.isEmpty()) return List.of();
        var entries = new ArrayList<Map.Entry<StockScore, Double>>(scores.size());
        for (var s : scores) entries.add(new AbstractMap.SimpleEntry<>(s, s.valueScore()));
        return IndustryScoreNormalizer.normalize(entries, tagFn).stream()
            .map(Map.Entry::getKey).toList();
    }

    /** 收尾日志格式（单独抽出便于单测断言）。 */
    static String summaryLine(int scored, int exceptions, long dbRejectedQueries,
                              int dbRejectedStocks, long elapsedMs) {
        return "Scored %d stocks (%d exceptions, %d db-rejected queries, %d db-rejected stocks) in %dms"
            .formatted(scored, exceptions, dbRejectedQueries, dbRejectedStocks, elapsedMs);
    }

    /** 有被拒查询就必须 WARN —— 0 failed 不代表结果完整。 */
    static boolean shouldWarn(long dbRejectedQueries) {
        return dbRejectedQueries > 0;
    }

    public List<StockScore> scoreAll(int maxStocks) {
        return scoreAll(maxStocks, "value");
    }

    /**
     * 自定义画像评分（E3）：内置 Factor + custom refs（来自 FactorRunService），
     * 复用同一 K 线/基本面/流动性/ST 过滤；不改现有 scoreAll。
     */
    /**
     * 自定义画像评分（E5c-1）：从 CustomFactorPanelStore 读 asOf 当日 PIT 面板（按 per-ref
     * effective params 定位 key），不使用 FactorRunService/latest 指针。params 经共享
     * CustomRefParams.normalize 做形态 + DSL 校验。
     */
    public com.jujin.harness.factor.score.CustomScoreBatch scoreAllCustom(
            int maxStocks,
            com.jujin.harness.factor.score.CustomScoringProfile profile,
            com.jujin.harness.factor.score.CustomFactorScorer scorer,
            com.jujin.harness.factor.panel.CustomFactorPanelStore panels,
            Map<String, ?> params,
            LocalDate asOf,
            java.util.function.BooleanSupplier cancelled) {
        if (profile == null || scorer == null) {
            throw new IllegalArgumentException("profile/scorer 不能为空");
        }
        if (asOf == null || asOf.isAfter(com.jujin.harness.market.TimeUtils.nowCn())) {
            throw new IllegalArgumentException("asOf 不能为空或晚于今天");
        }
        var customKeys = profile.weights().keySet().stream()
            .filter(k -> k != null && k.startsWith("custom:")).sorted().toList();
        Map<String, Map<String, Object>> refParams;
        if (customKeys.isEmpty()) {
            refParams = com.jujin.harness.factor.score.CustomRefParams.normalize(profile,
                panels != null ? panels.registry() : null, params);
        } else {
            if (panels == null) {
                throw new IllegalArgumentException("profile 含 custom 因子但 panels 未提供");
            }
            refParams = com.jujin.harness.factor.score.CustomRefParams.normalize(profile,
                panels.registry(), params);
        }
        // 严格 PIT：只读 asOf 当日截面，缺失不填（scorer 计 missing/coverage<1）。
        var panelMaps = new LinkedHashMap<String, Map<String, Double>>();
        if (!customKeys.isEmpty()) {
            try (var lease = com.jujin.harness.factor.panel.CustomFactorPanelStore
                    .acquireSharedLease()) {
                for (String ref : customKeys) {
                    var key = panels.key(ref, refParams.getOrDefault(ref, Map.of()), "CN");
                    panelMaps.put(ref, panels.read(key, asOf.toString()));
                }
            }
        }
        var kline = readPool.klineStore();
        var fin = readPool.fundamentalsStore();
        var results = new ArrayList<com.jujin.harness.factor.score.CustomStockScore>();
        int scanned = 0, skipped = 0, errors = 0, dbRejected = 0;
        for (String code : stockInfoIndex.allCnCodes(asOf)) {
            if (cancelled != null && cancelled.getAsBoolean()) break;
            scanned++;
            try {
                var identity = stockInfoIndex.getIdentity(code, asOf);
                if (identity == null) { skipped++; continue; }
                if (isStStock(identity.name())) { skipped++; continue; }
                var bars = kline.query(code, Market.CN, KLineStore.Period.DAILY,
                    asOf.minusDays(400), asOf, KLineStore.ADJUST_QFQ, asOf);
                if (!UniverseFilter.isLiquid(code, asOf, bars)) { skipped++; continue; }
                var fundLines = fin.queryHistoryStrict(code, asOf, 90, 16);
                StockFactors factors = factorEngine.compute(identity, asOf, bars, fundLines);
                if (factors.available() < 3) { skipped++; continue; }
                var customValues = new LinkedHashMap<String, Double>();
                for (String key : customKeys) {
                    Double v = panelMaps.getOrDefault(key, Map.of()).get(code);
                    if (v != null) customValues.put(key, v);
                }
                var score = scorer.score(factors, customValues, profile);
                results.add(new com.jujin.harness.factor.score.CustomStockScore(
                    code, identity.name(), score.score(), score.coverage(),
                    score.missing()));
            } catch (DbContention.DbRejectedException ignored) {
                dbRejected++;
            } catch (KLineStore.AdjustmentMismatchException | KLineStore.FactorCoverageException e) {
                throw e; // PIT 数据错误不得被 per-code skip 吞成空/部分结果
            } catch (Exception e) {
                errors++;
                LOG.debug("Custom score failed for {}: {}", code, e.getMessage());
            }
        }
        results.sort((a, b) -> Double.compare(b.score(), a.score()));
        int scored = results.size();
        if (maxStocks > 0 && results.size() > maxStocks) {
            results = new ArrayList<>(results.subList(0, maxStocks));
        }
        return new com.jujin.harness.factor.score.CustomScoreBatch(results, scanned, scored,
            skipped, errors, dbRejected);
    }

    private static boolean isStStock(String name) {
        if (name == null || name.isBlank()) return true;
        var upper = name.toUpperCase().strip();
        return upper.startsWith("*ST") || upper.startsWith("ST")
            || upper.startsWith("SST") || upper.startsWith("S*ST")
            || upper.startsWith("NST") || upper.contains("退");
    }

    /** 单只股票评分（自取数据，走评分私有池）。返回 null 表示数据不足以评分。 */
    public StockScore scoreStock(StockIdentity stock) {
        var asOf = com.jujin.harness.market.TimeUtils.nowCn();
        var bars = readPool.klineStore().query(stock.code(), Market.CN,
            KLineStore.Period.DAILY, asOf.minusDays(400), asOf, KLineStore.ADJUST_QFQ, asOf);
        var fundLines = readPool.fundamentalsStore().queryHistory(stock.code(), asOf, 90, 16);
        return scoreStock(stock, asOf, bars, fundLines, null);
    }

    /** 用已取好的 K 线 + 基本面计算（批处理主路径：一次查询，流动性过滤与因子共用）。 */
    private StockScore scoreStock(StockIdentity stock, LocalDate asOf,
                                  List<? extends KLineBar> bars, List<String> fundLines,
                                  StrategyScoringPolicy policy) {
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

        // 预取的 K 线 + 基本面直接喂给因子引擎：FactorEngine 不再回查共享库
        StockFactors factors = factorEngine.compute(stock, asOf, bars, fundLines);

        if (factors.available() < 3) return null;
        // VALUE 与批量回测同口径：先过价值类别门，再做同行估值调整。
        if (policy != null && !policy.factorsPass().test(factors)) return null;

        double valueScore    = ScoringProfile.VALUE.score(factors);
        double garpScore     = ScoringProfile.GARP.score(factors);
        // 不再做进程内 EMA：历史 StockScore.fromFactors 用的是原始分，EMA 会让
        // 同一数据版本的实时榜/回测榜不可对照（F5）。平滑若要做，应作为独立展示字段。
        double momentumScore = ScoringProfile.MOMENTUM.score(factors);

        double fundamentalScore = mean(factors, Factor.ROE, Factor.GROSS_MARGIN,
            Factor.NET_MARGIN, Factor.STABILITY, Factor.CURRENT_RATIO);
        double techScore       = factors.get(Factor.MOMENTUM);
        double sentimentScore  = factors.get(Factor.SENTIMENT);
        double flowScore       = factors.get(Factor.FLOW);

        double valuationScore = cheapness(factors);
        double aiguScore = ScoringProfile.AIGU.score(factors);
        // 路线图用真实值（缺失才回退混沌 10）—— 右侧加仓/出货门依赖它，写死会静默关闭这些门
        double roadmap = factors.has(Factor.ROADMAP) ? factors.get(Factor.ROADMAP) : 10;

        var coverage = new LinkedHashMap<String, Double>();
        var missing = new LinkedHashMap<String, java.util.List<String>>();
        var contributions = new LinkedHashMap<String, Map<String, Double>>();
        for (var profile : ScoringProfile.values()) {
            var detail = factors.scoreDetail(profile.weights());
            coverage.put(profile.id(), Math.round(detail.coverage() * 10000) / 10000.0);
            missing.put(profile.id(), detail.missing().stream().map(Enum::name).toList());
            var cm = new LinkedHashMap<String, Double>();
            detail.contributions().forEach((k, v) ->
                cm.put(k.name(), Math.round(v * 100000) / 100000.0));
            contributions.put(profile.id(), cm);
        }
        return new StockScore(
            stock.code(), stock.name(), industry,
            round(techScore), round(fundamentalScore), round(sentimentScore), round(flowScore),
            round(valueScore), round(momentumScore), round(garpScore), round(valuationScore),
            round(roadmap), round(aiguScore), 0, StockScore.valuationMap(factors),
            coverage, missing, contributions);
    }

    private static boolean qualityGateOk(StrategyScoringPolicy policy, List<String> fundLines) {
        return policy.gatesPass().test(fundLines);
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
        if (f.has(Factor.PS)) { sum += 100 - f.get(Factor.PS); n++; }
        return n == 0 ? 50 : sum / n;
    }

    private static double round(double v) {
        return new BigDecimal(v).setScale(1, RoundingMode.HALF_UP).doubleValue();
    }
}
