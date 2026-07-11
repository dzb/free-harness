package com.jujin.agent.backtest;

import com.jujin.agent.backtest.trade.TradingStrategy;
import com.jujin.agent.strategy.StrategyDef;
import com.jujin.agent.strategy.StrategyWeights;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 权重校准器 — 训练/测试集分离 + 复合评分 + 过拟合检测 + 自动保存。
 *
 * <h3>校准流程</h3>
 * <pre>
 * 1. 训练集 grid search → 选出 topK（复合分最高）
 * 2. 测试集验证 topK → 检查过拟合
 * 3. 通过验证的最优权重 → 自动保存
 * </pre>
 */
public final class WeightCalibrator {

    private static final Logger LOG = LoggerFactory.getLogger(WeightCalibrator.class);

    private final BacktestEngine engine;
    private final MarketDataAccess market;
    private final BacktestSerializer serializer;
    private final ScoringSignalProvider scorerTemplate;  // 用来 freshCopy()

    public WeightCalibrator(BacktestEngine engine, MarketDataAccess market,
                             BacktestSerializer serializer,
                             ScoringSignalProvider scorerTemplate) {
        this.engine = engine;
        this.market = market;
        this.serializer = serializer;
        this.scorerTemplate = scorerTemplate;
    }

    /**
     * 运行校准。
     *
     * @param strategy     交易策略
     * @param candidates   候选权重列表
     * @param trainStart   训练集开始
     * @param trainEnd     训练集结束
     * @param testStart    测试集开始
     * @param testEnd      测试集结束
     */
    public CalibrationResult calibrate(TradingStrategy strategy,
                                        List<double[]> weightCandidates,
                                        List<int[]> thresholdCandidates,
                                        LocalDate trainStart, LocalDate trainEnd,
                                        LocalDate testStart, LocalDate testEnd) {
        var def = strategy.definition();
        var benchmark = def.benchmarkCode();

        int totalCandidates = weightCandidates.size() * thresholdCandidates.size();
        LOG.info("Calibrating {}: {} weights × {} thresholds = {} total, train {}-{}, test {}-{}, benchmark={}",
            def.id(), weightCandidates.size(), thresholdCandidates.size(), totalCandidates,
            trainStart, trainEnd, testStart, testEnd, benchmark);

        // ══ Phase 1: 训练集 grid search (并行) ══
        int threads = Math.min(totalCandidates, Runtime.getRuntime().availableProcessors());
        var trainResults = new ConcurrentLinkedQueue<WeightTrial>();
        var counter = new AtomicInteger(0);
        try (var executor = Executors.newFixedThreadPool(threads, r -> {
            var t = new Thread(r); t.setName("calib-train"); return t;
        })) {
            var futures = new ArrayList<Future<?>>();
            for (double[] w : weightCandidates) {
                for (int[] th : thresholdCandidates) {
                    final var weights = w; final var thresholds = th;
                    futures.add(executor.submit(() -> {
                        var sp = scorerTemplate.freshCopy()
                            .withOverride(new StrategyDef.Override(def, weights))
                            .withThresholds(thresholds[0], thresholds[1], thresholds[2]);
                        var config = BacktestConfig.standard(trainStart, trainEnd);
                        var pf = new PortfolioManager(config.initialCapital());
                        var result = engine.run(config, sp, market, pf);
                        double score = CalibrationScorer.score(result.metrics());
                        if (score > 0) {
                            trainResults.add(new WeightTrial(weights, result.metrics(), score, thresholds));
                        }
                        int n = counter.incrementAndGet();
                        if (n % 8 == 0) {
                            LOG.info("  train [{}/{}] done", n, totalCandidates);
                        }
                    }));
                }
            }
            for (var f : futures) f.get();
        } catch (Exception e) {
            LOG.warn("Parallel calibration interrupted: {}", e.getMessage());
        }

        var trainList = new ArrayList<>(trainResults);
        trainList.sort((a, b) -> Double.compare(b.score, a.score));
        int topK = Math.min(5, trainList.size());
        var topResults = trainList.subList(0, topK);
        LOG.info("Train top {}: {}",
            topK, topResults.stream().map(t ->
                String.format("(score=%.3f sharpe=%.2f)", t.score, t.metrics.sharpe())
            ).toList());

        // ══ Phase 2: 测试集验证 (串行，只 topK, 使用策略自配基准) ══
        var validationResults = new ArrayList<WeightTrial>();
        for (var trial : topResults) {
            var modifiedDef = new StrategyDef.Override(def, trial.weights);
            var sp = scorerTemplate.freshCopy()
                .withOverride(modifiedDef)
                .withThresholds(trial.thresholds[0], trial.thresholds[1], trial.thresholds[2]);
            var config = new BacktestConfig(testStart, testEnd, 1.0,
                BacktestConfig.DEFAULT_STAMP_TAX, BacktestConfig.DEFAULT_COMMISSION,
                BacktestConfig.DEFAULT_SLIPPAGE, benchmark);
            var pf = new PortfolioManager(config.initialCapital());
            var result = engine.run(config, sp, market, pf);
            double testScore = CalibrationScorer.score(result.metrics());
            validationResults.add(new WeightTrial(trial.weights, result.metrics(), testScore, trial.thresholds));
            LOG.info("  test weights={} th=[{},{},{}]: score={:.3f} sharpe={:.2f} dd={:.1f}%",
                Arrays.toString(trial.weights), trial.thresholds[0], trial.thresholds[1], trial.thresholds[2],
                testScore, result.metrics().sharpe(), result.metrics().maxDrawdown() * 100);
        }

        if (validationResults.isEmpty()) {
            LOG.warn("All validation trials filtered out — no viable calibration found");
            return new CalibrationResult(null, 0, 0, false, List.of(),
                trainStart, trainEnd, testStart, testEnd, benchmark);
        }

        validationResults.sort((a, b) -> Double.compare(b.score, a.score));
        var best = validationResults.get(0);
        // 精确匹配: weights + thresholds
        var bestTrain = trainResults.stream()
            .filter(t -> Arrays.equals(t.weights, best.weights)
                && Arrays.equals(t.thresholds, best.thresholds))
            .findFirst().orElse(null);

        // ══ Phase 3: 过拟合检测 ══
        boolean overfit = bestTrain != null
            && CalibrationScorer.isOverfit(bestTrain.metrics.sharpe(), best.metrics.sharpe());
        if (overfit) {
            LOG.warn("OVERFIT DETECTED: train sharpe={:.2f} test sharpe={:.2f} — weights NOT auto-saved",
                bestTrain.metrics.sharpe(), best.metrics.sharpe());
        }

        // ══ Phase 4: 自动保存（仅通过验证的） ══
        if (!overfit && best.score > 0) {
            var cal = new StrategyWeights.Calibration(
                def.id(), best.weights, best.metrics.sharpe(),
                LocalDate.now(), totalCandidates);
            StrategyWeights.save(cal);
            LOG.info("Auto-saved calibrated weights for {}: sharpe={:.2f} dd={:.1f}% weights={}",
                def.id(), best.metrics.sharpe(),
                best.metrics.maxDrawdown() * 100, Arrays.toString(best.weights));
        }

        // 构建返回结果
        var allResults = new ArrayList<Map<String, Object>>();
        for (var t : validationResults) {
            var m = new LinkedHashMap<String, Object>();
            m.put("weights", Arrays.toString(t.weights));
            m.put("trainScore", bestTrain != null && Arrays.equals(bestTrain.weights, t.weights)
                ? bestTrain.score : 0);
            m.put("testScore", t.score);
            m.put("sharpe", t.metrics.sharpe());
            m.put("sortino", t.metrics.sortino());
            m.put("calmar", t.metrics.calmar());
            m.put("totalReturn", t.metrics.totalReturn());
            m.put("maxDrawdown", t.metrics.maxDrawdown());
            allResults.add(m);
        }

        return new CalibrationResult(
            best.weights, best.metrics.sharpe(), best.score,
            overfit, allResults,
            trainStart, trainEnd, testStart, testEnd, benchmark);
    }

    /** 生成择时阈值候选。约束: 90≥t5>t3>t1≥30。覆盖独立变化场景。 */
    public static List<int[]> generateThresholdGrid() {
        var result = new ArrayList<int[]>();
        // 默认值
        result.add(new int[]{75, 60, 45});
        // 整体偏移（保留）
        result.add(new int[]{80, 65, 50});
        result.add(new int[]{70, 55, 40});
        // 独立变化：t5 变，t3/t1 不变
        result.add(new int[]{80, 60, 45});
        result.add(new int[]{70, 60, 45});
        // t1 变，t5/t3 不变（加宽低位带）
        result.add(new int[]{75, 60, 40});
        // 紧凑型：间距压缩
        result.add(new int[]{75, 65, 50});
        return result;
    }

    /** 生成候选权重网格。 */
    public static List<double[]> generateWeightGrid(StrategyDef base, int steps) {
        var result = new ArrayList<double[]>();
        double[] baseW = base.weights();
        double step = 0.05;
        for (int i = -steps; i <= steps; i += 2) {
            for (int j = -steps; j <= steps; j += 2) {
                for (int k = -steps; k <= steps; k += 2) {
                    double w0 = baseW[0] + i * step;
                    double w1 = baseW[1] + j * step;
                    double w2 = baseW[2] + k * step;
                    double w3 = 1.0 - w0 - w1 - w2;
                    if (w0 >= 0 && w0 <= 0.6 && w1 >= 0 && w1 <= 0.8
                        && w2 >= 0 && w2 <= 0.5 && w3 >= 0 && w3 <= 0.4) {
                        result.add(new double[]{w0, w1, w2, w3});
                    }
                }
            }
        }
        if (result.isEmpty()) result.add(baseW);
        LOG.info("Generated {} weight candidates from {} steps", result.size(), steps);
        return result;
    }

    // ═══════════════════════════════════════════════════════
    // 数据模型
    // ═══════════════════════════════════════════════════════

    private record WeightTrial(double[] weights, BacktestMetrics metrics, double score,
                                int[] thresholds) {}

    public record CalibrationResult(
        double[]   bestWeights,
        double     bestSharpe,
        double     bestScore,        // 测试集复合分
        boolean    overfit,          // 是否检测到过拟合
        List<Map<String, Object>> allResults,
        LocalDate  trainStart,
        LocalDate  trainEnd,
        LocalDate  testStart,
        LocalDate  testEnd,
        String     benchmarkCode
    ) {}
}
