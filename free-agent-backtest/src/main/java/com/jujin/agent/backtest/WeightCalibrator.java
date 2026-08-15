package com.jujin.agent.backtest;

import com.jujin.agent.backtest.trade.GarpStrategy;
import com.jujin.agent.backtest.trade.MomentumStrategy;
import com.jujin.agent.backtest.trade.TradingStrategy;
import com.jujin.agent.backtest.trade.ValueStrategy;
import com.jujin.agent.data.service.SectorRSService;
import com.jujin.agent.data.service.StockInfoIndex;
import com.jujin.agent.data.db.FinDataStore;
import com.jujin.agent.data.db.KlineStore;
import com.jujin.agent.strategy.FactorEngine;
import com.jujin.agent.strategy.SectorHeatService;
import com.jujin.agent.strategy.StrategyDef;
import com.jujin.agent.strategy.StrategyWeights;
import com.jujin.agent.strategy.BatchFactorPipeline;
import com.jujin.freeway.ioc.EventBus;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;

/**
 * 权重校准器 — 4 维权重网格搜索 + 训练/测试验证 + 过拟合检测 + 自动保存。
 *
 * <h3>校准流程</h3>
 * <pre>
 * Phase 1: 生成候选权重（逐维度 ±step / steps 扰动，保持权重归一化）
 * Phase 2: 训练集并行回测 → CalibrationScorer 排序
 * Phase 3: TopK 测试集验证
 * Phase 4: 过拟合检测（训练夏普/测试夏普 差 &gt;30% → 警告）
 * Phase 5: 通过验证的 → StrategyWeights.save() → 即刻生效
 * </pre>
 *
 * <p>注意：当前校准作用于 4 维复合权重 [tech, fund, sent, flow]（旧评分路径），
 * 影响 {@link StrategyDef#composite(double, double, double, double)} 的结果。
 * 因子级权重（新评分路径）由 {@link StrategyDef#score} 使用，不在本校准范围内。
 */
public final class WeightCalibrator {

    private static final Logger LOG = LoggerFactory.getLogger(WeightCalibrator.class);

    private final BacktestEngine engine;
    private final StockInfoIndex stockInfoIndex;
    private final FactorEngine factorEngine;
    private final KlineStore klineStore;
    private final FinDataStore finDataStore;
    private final SectorHeatService sectorHeatService;
    private final SectorRSService sectorRSService;
    private final EventBus eventBus;
    private final BatchFactorPipeline batchPipeline;

    /** 训练集评价: 复合评分权重 */
    private static final double W_SHARPE = 0.4;
    private static final double W_SORTINO = 0.2;
    private static final double W_CALMAR = 0.2;
    private static final double W_EXCESS_RET = 0.2;
    /** 硬淘汰: 最大回撤 &gt;30% 或 胜率 &lt;35% */
    private static final double MAX_DRAWDOWN_CUTOFF = 0.30;
    private static final double MIN_WIN_RATE = 0.35;
    /** 过拟合检测: 训练夏普比测试夏普高的比例 &gt;此值 → 过拟合 */
    private static final double OVERFIT_THRESHOLD = 1.30;
    /** 测试集验证 TopK */
    private static final int TOP_K = 5;

    @Inject
    public WeightCalibrator(BacktestEngine engine,
                            StockInfoIndex stockInfoIndex,
                            FactorEngine factorEngine,
                            KlineStore klineStore,
                            FinDataStore finDataStore,
                            SectorHeatService sectorHeatService,
                            SectorRSService sectorRSService,
                            EventBus eventBus,
                            BatchFactorPipeline batchPipeline) {
        this.engine = engine;
        this.stockInfoIndex = stockInfoIndex;
        this.factorEngine = factorEngine;
        this.klineStore = klineStore;
        this.finDataStore = finDataStore;
        this.sectorHeatService = sectorHeatService;
        this.sectorRSService = sectorRSService;
        this.eventBus = eventBus;
        this.batchPipeline = batchPipeline;
    }

    /**
     * 运行一次完整的权重校准。
     *
     * @param strategyId  策略标识 (momentum/value/garp)
     * @param steps       网格步数（1=±5pp, 2=±2.5pp, 以此类推）
     * @param trainStart  训练集开始
     * @param trainEnd    训练集结束
     * @param testStart   测试集开始
     * @param testEnd     测试集结束
     * @return 校准结果
     */
    public CalibrationResult calibrate(String strategyId, int steps,
                                        LocalDate trainStart, LocalDate trainEnd,
                                        LocalDate testStart, LocalDate testEnd) {
        LOG.info("WeightCalibrator: strategy={}, steps={}, train={}~{}, test={}~{}",
            strategyId, steps, trainStart, trainEnd, testStart, testEnd);

        var def = StrategyDef.fromId(strategyId);
        double[] baseWeights = def.weights();

        // ══ Phase 1: 生成候选权重 ══
        var candidates = generateCandidates(baseWeights, steps);
        LOG.info("Phase 1: generated {} candidates from base={}", candidates.size(),
            Arrays.toString(baseWeights));

        // ══ Phase 2: 训练集并行回测 ══
        var scored = evaluateCandidates(strategyId, def, candidates,
            trainStart, trainEnd);
        if (scored.isEmpty()) {
            LOG.warn("Phase 2: all candidates failed training evaluation");
            return new CalibrationResult(strategyId, baseWeights, null,
                trainStart, trainEnd, testStart, testEnd,
                0, List.of(), 0, 0, "all_failed", false);
        }

        // 按复合评分降序
        scored.sort((a, b) -> Double.compare(b.score(), a.score()));

        double bestSharpe = scored.get(0).sharpe();
        double[] bestWeights = scored.get(0).weights();
        double bestScore = scored.get(0).score();

        LOG.info("Phase 2 done: best candidate sharpe={}, score={}, weights={}",
            String.format("%.2f", bestSharpe), String.format("%.2f", bestScore),
            Arrays.toString(bestWeights));

        // ══ Phase 3: 测试集 TopK 验证 ══
        var topK = scored.stream().limit(TOP_K).toList();
        var testScored = evaluateCandidates(strategyId, def,
            topK.stream().map(CandidateResult::weights).toList(),
            testStart, testEnd);

        // 测试集只做验证，不参与权重选择（避免测试集泄漏）
        double testSharpe = 0;
        if (!testScored.isEmpty()) {
            testScored.sort((a, b) -> Double.compare(b.score(), a.score()));
            testSharpe = testScored.get(0).sharpe();
        }
        LOG.info("Phase 3: test set best sharpe={}", String.format("%.2f", testSharpe));

        // ══ Phase 4: 过拟合检测 ══
        double trainTestRatio = testSharpe > 0 ? scored.get(0).sharpe() / testSharpe : 2.0;
        boolean overfit = trainTestRatio > OVERFIT_THRESHOLD;
        String overfitMsg;
        if (overfit) {
            overfitMsg = String.format("overfit_warning (train/test sharpe ratio=%.2f)", trainTestRatio);
            LOG.warn("Phase 4: OVERFIT detected! trainSharpe={}, testSharpe={}, ratio={}",
                String.format("%.2f", scored.get(0).sharpe()),
                String.format("%.2f", testSharpe),
                String.format("%.2f", trainTestRatio));
        } else {
            overfitMsg = "ok";
            LOG.info("Phase 4: overfit check passed (ratio={})",
                String.format("%.2f", trainTestRatio));
        }

        // ══ Phase 5: 保存最佳权重 ══
        boolean autoSaved = false;
        if (!overfit && testSharpe > 0) {
            var cal = new StrategyWeights.Calibration(
                strategyId, bestWeights, bestSharpe, LocalDate.now(), candidates.size());
            StrategyWeights.save(cal);
            autoSaved = true;
            LOG.info("Phase 5: saved best weights to {}", strategyId + ".json");
        } else {
            LOG.info("Phase 5: skipped save (overfit={}, testSharpe={})", overfit, testSharpe);
        }

        return new CalibrationResult(
            strategyId, bestWeights, null,
            trainStart, trainEnd, testStart, testEnd,
            candidates.size(), scored.stream().map(CandidateResult::weights).toList(),
            bestSharpe, bestScore, overfitMsg, autoSaved);
    }

    // ═══════════════════════════════════════════════════════════════
    // 候选权重生成
    // ═══════════════════════════════════════════════════════════════

    /**
     * 逐维度扰动: 每个维度分别 +step 和 -step，其他维度等比分配保持归一化。
     * 步长 = 0.05 / steps（steps=1 → ±5pp, steps=2 → ±2.5pp）。
     */
    static List<double[]> generateCandidates(double[] base, int steps) {
        var list = new ArrayList<double[]>();
        list.add(base.clone()); // 不加权（基准）

        double stepSize = 0.05 / Math.max(1, steps);
        for (int dim = 0; dim < 4; dim++) {
            for (int dir = -1; dir <= 1; dir += 2) {
                double[] w = base.clone();
                w[dim] += dir * stepSize;

                // 其他维度等比反向调整保持 sum ≈ 1.0
                double adjustment = -dir * stepSize / 3.0;
                boolean valid = true;
                for (int j = 0; j < 4; j++) {
                    if (j == dim) continue;
                    w[j] += adjustment;
                    if (w[j] < 0 || w[j] > 1) { valid = false; break; }
                }
                if (valid && w[dim] >= 0 && w[dim] <= 1) {
                    // 去重
                    boolean dup = false;
                    for (var existing : list) {
                        if (Arrays.equals(existing, w)) { dup = true; break; }
                    }
                    if (!dup) list.add(w);
                }
            }
        }
        return list;
    }

    // ═══════════════════════════════════════════════════════════════
    // 并行回测评估
    // ═══════════════════════════════════════════════════════════════

    private List<CandidateResult> evaluateCandidates(
            String strategyId, StrategyDef def,
            List<double[]> candidates,
            LocalDate start, LocalDate end) {
        if (candidates.isEmpty()) return List.of();

        var results = new CopyOnWriteArrayList<CandidateResult>();
        var executor = Executors.newVirtualThreadPerTaskExecutor();

        try (executor) {
            var futures = new ArrayList<Future<?>>();
            for (double[] weights : candidates) {
                var f = executor.submit(() -> {
                    var r = evaluateSingle(strategyId, def, weights, start, end);
                    if (r != null) results.add(r);
                });
                futures.add(f);
            }
            // 等待全部完成
            for (var f : futures) {
                try { f.get(30, TimeUnit.MINUTES); }
                catch (Exception e) {
                    LOG.warn("Candidate evaluation failed: {}", e.getMessage());
                }
            }
        }

        return List.copyOf(results);
    }

    /**
     * 评估单组候选权重。
     * 通过 StrategyDef.Override 使 ScoringSignalProvider 使用被覆写的 composite 分排序，
     * 从而让 4 维权重校准影响选股排名。
     */
    private CandidateResult evaluateSingle(
            String strategyId, StrategyDef def,
            double[] weights, LocalDate start, LocalDate end) {
        try {
            var config = new BacktestConfig(start, end, 1_000_000, def.benchmarkCode(), 0);

            var override = new StrategyDef.Override(def, weights);
            var tradingStrategy = createStrategy(strategyId);
            // 传入 override weights，使 SignalProvider 按 composite(override) 排序
            var provider = createScoringProvider(tradingStrategy, override);
            // 每个候选独立的市场数据访问实例：snapshotCache/基准K线/价格map 互不串扰
            var md = new KlineMarketDataAccess(klineStore, stockInfoIndex,
                sectorHeatService, def.benchmarkCode());
            boolean contrarian = "value".equals(strategyId);
            var portfolio = new PortfolioManager(config.initialCapital(),
                StrategyParams.defaultsFor(strategyId).trade().singleMaxPct() / 100.0,
                StrategyParams.defaultsFor(strategyId).trade().cashBufferPct() / 100.0,
                contrarian);
            var result = engine.runPipelined(config, provider, md, portfolio, eventBus);

            var m = result.metrics();
            if (m.maxDrawdown() > MAX_DRAWDOWN_CUTOFF || m.winRate() < MIN_WIN_RATE) {
                return null; // 硬淘汰
            }

            double score = calibrationScore(m);
            return new CandidateResult(weights, score, m.sharpe(), m);
        } catch (Exception e) {
            LOG.debug("Candidate evaluation error: {}", e.getMessage());
            return null;
        }
    }

    /** 复合校准评分 = sharpe×0.4 + sortino×0.2 + calmar×0.2 + (超额收益/回撤)×0.2 */
    static double calibrationScore(BacktestMetrics m) {
        // 统一用累计口径：年化收益与累计基准收益混用会随回测区间长度放大超额
        double excessRet = m.totalReturn() - m.benchmarkReturn();
        double excessRiskRatio = m.maxDrawdown() > 0.01
            ? excessRet / m.maxDrawdown() : 0;
        return m.sharpe() * W_SHARPE
            + m.sortino() * W_SORTINO
            + m.calmar() * W_CALMAR
            + excessRiskRatio * W_EXCESS_RET;
    }

    private TradingStrategy createStrategy(String strategyId) {
        return switch (strategyId.toLowerCase()) {
            case "value", "valuecontrarian" -> new ValueStrategy(
                StrategyParams.defaultsFor("value").trade(),
                StrategyParams.defaultsFor("value").timing(),
                sectorRSService);
            case "garp", "growth" -> new GarpStrategy();
            default -> new MomentumStrategy(StrategyParams.momentum().trade(),
                StrategyParams.momentum().timing());
        };
    }

    /** 创建评分信号源，注入权重覆盖使校准起效。 */
    private ScoringSignalProvider createScoringProvider(
            TradingStrategy strategy, StrategyDef.Override override) {
        var provider = new ScoringSignalProvider(
            strategy, stockInfoIndex, factorEngine,
            klineStore, finDataStore, sectorHeatService, batchPipeline);
        return provider.withRankingOverride(override);
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据类
    // ═══════════════════════════════════════════════════════════════

    /** 单项候选评估结果。 */
    public record CandidateResult(
        double[]    weights,
        double      score,        // 复合校准评分
        double      sharpe,
        BacktestMetrics metrics
    ) {}

    /** 校准完整结果。 */
    public record CalibrationResult(
        String        strategyId,
        double[]      bestWeights,
        Void          unused,         // 保留扩展
        LocalDate     trainStart,
        LocalDate     trainEnd,
        LocalDate     testStart,
        LocalDate     testEnd,
        int           candidates,
        List<double[]> candidateWeights,
        double        bestSharpe,
        double        bestScore,
        String        overfit,
        boolean       autoSaved
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("strategyId", strategyId);
            var bw = new ArrayList<Double>();
            for (double w : bestWeights) bw.add(Math.round(w * 1000) / 1000.0);
            m.put("bestWeights", bw);
            m.put("candidates", candidates);
            m.put("bestSharpe", Math.round(bestSharpe * 100) / 100.0);
            m.put("bestScore", Math.round(bestScore * 100) / 100.0);
            m.put("overfit", overfit);
            m.put("autoSaved", autoSaved);
            m.put("trainStart", trainStart.toString());
            m.put("trainEnd", trainEnd.toString());
            m.put("testStart", testStart.toString());
            m.put("testEnd", testEnd.toString());
            return m;
        }
    }
}
