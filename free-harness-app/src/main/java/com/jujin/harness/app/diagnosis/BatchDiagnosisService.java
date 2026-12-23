package com.jujin.harness.app.diagnosis;

import com.jujin.harness.strategy.BatchScoreEngine;
import com.jujin.harness.strategy.RecommendationService;
import com.jujin.harness.strategy.StockScore;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * 批量诊股服务 — 全量A股量化评分 + 结果存储 + 查询。
 *
 * <p>两阶段：
 * <ol>
 *   <li>全量评分（无 LLM，5534 只纯计算）</li>
 *   <li>每日荐股文件产出（recommendations/latest）</li>
 * </ol>
 * LLM 诊股不经本服务 — 由前端逐只触发或 scheduler auto_diag（light）承担。
 *
 * <p>结果保存到 {@code outputs/batch/{date}/} 目录，支持定时调度。
 */
public final class BatchDiagnosisService {

    private static final Logger LOG = LoggerFactory.getLogger(BatchDiagnosisService.class);

    private final BatchScoreEngine scoreEngine;
    private final RecommendationService recommendationService;
    private final Path dataRoot;
    private final com.jujin.harness.backtest.plugin.StrategyPluginRegistry plugins;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean cancelled;

    private volatile BatchRunStatus lastStatus;

    /**
     * 独立评分的策略 — value/momentum/garp 各自 gate/宇宙互斥
     *（BSE 排除仅 value、动量门禁仅 momentum），必须各跑一轮、各存一份，
     * 不能用一轮 value 结果重排冒充三策略。
     */
    public static final List<String> SCORING_STRATEGIES = List.of("value", "momentum", "garp", "aigu");

    @Inject
    public BatchDiagnosisService(@Inject("dataRoot") Path dataRoot, BatchScoreEngine scoreEngine,
                                  RecommendationService recommendationService,
                                  com.jujin.harness.backtest.plugin.StrategyPluginRegistry plugins) {
        this.dataRoot = dataRoot;
        this.scoreEngine = scoreEngine;
        this.recommendationService = recommendationService;
        this.plugins = plugins;
    }

    /** Compatibility constructor for unit tests/old wiring (profile-only policy fallback). */
    public BatchDiagnosisService(Path dataRoot, BatchScoreEngine scoreEngine,
                                  RecommendationService recommendationService) {
        this(dataRoot, scoreEngine, recommendationService, null);
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /** 是否正在运行。 */
    public boolean isRunning() { return running.get(); }

    /** 取消运行中的批量评分。 */
    public void cancel() { cancelled = true; }

    /**
     * 触发一次全量批量评分。返回本次运行结果。
     *
     * <p>维护窗口（DataPack 导入）内拒绝发起——分钟级批量评分绝不能与换库竞争
     * （2026-11-18-R2 A1）。被拒以 skipped 状态返回（定时/手动触发都可见），不抛异常。
     */
    public BatchRunStatus run() {
        if (!running.compareAndSet(false, true)) {
            LOG.warn("Batch diagnosis already running");
            return lastStatus != null ? lastStatus
                : new BatchRunStatus(com.jujin.harness.market.TimeUtils.nowCn(), "idle", 0, 0, List.of(), Map.of());
        }
        cancelled = false;
        com.jujin.harness.market.analytics.AnalyticsWarmup.request("batch-score");
        try {
            return com.jujin.harness.app.ops.MaintenanceGuard.withLease("batch-score", this::executeRun);
        } catch (com.jujin.harness.app.ops.MaintenanceGuard.MaintenanceRejectedException e) {
            LOG.warn("Batch scoring skipped: {}", e.getMessage());
            var status = new BatchRunStatus(com.jujin.harness.market.TimeUtils.nowCn(),
                "skipped: " + e.getMessage(), 0, 0, List.of(), Map.of());
            lastStatus = status;
            return status;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("批量评分执行失败: " + e.getMessage(), e);
        } finally {
            running.set(false);
        }
    }

    /** 获取最近一次运行的状态。 */
    public BatchRunStatus getLastStatus() {
        if (lastStatus != null) return lastStatus;
        return loadLatest();
    }

    /** 最近一个有指定策略评分文件的日期；没有返回 empty。自动跳过空日期/失败批次。 */
    public Optional<LocalDate> latestScoreDate(String strategy) {
        Path root = dataRoot.resolve("outputs/batch");
        if (!Files.isDirectory(root)) return Optional.empty();
        try (var dirs = Files.list(root)) {
            return dirs.filter(Files::isDirectory)
                .map(p -> p.getFileName().toString())
                .filter(name -> name.matches("\\d{4}-\\d{2}-\\d{2}"))
                .map(name -> {
                    try { return LocalDate.parse(name); }
                    catch (Exception e) { return null; }
                })
                .filter(Objects::nonNull)
                .filter(d -> hasScores(d, strategy))
                .max(Comparator.naturalOrder());
        } catch (Exception e) {
            LOG.warn("latestScoreDate scan failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** 评分文件存在且有内容；空文件/失败批次不能作为“最近日期”。 */
    private boolean hasScores(LocalDate date, String strategy) {
        Path f = strategy == null ? scoresFile(date) : scoresFile(date, strategy);
        try {
            return Files.isRegularFile(f) && Files.size(f) > 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 查询指定日期的评分结果。
     *
     * @param date     日期
     * @param topN     返回前 N 名（0 = 全部）
     * @param strategy 策略筛选: "value"|"momentum"|"growth"|"garp"|null。
     *                 三策略各有独立评分文件（scores_{strategy}.jsonl）；
     *                 strategy 为空读 legacy scores.jsonl（= value）。
     */
    public List<StockScore> queryScores(LocalDate date, int topN, String strategy) {
        String norm = strategy != null && !strategy.isBlank() ? strategy.toLowerCase() : null;
        if ("growth".equals(norm)) norm = "garp";
        Path dedicated = norm != null ? scoresFile(date, norm) : null;
        if (dedicated != null && Files.exists(dedicated)) {
            var all = readScores(dedicated);
            var strat = norm;
            all.sort(Comparator.comparingDouble((StockScore s) -> s.compositeFor(strat)).reversed());
            if (topN > 0 && all.size() > topN) all = new ArrayList<>(all.subList(0, topN));
            return all;
        }
        // 回退：legacy 单文件（跨版本旧日期无分策略文件时沿用旧过滤口径）
        var file = scoresFile(date);
        if (!Files.exists(file)) return List.of();

        var all = readScores(file);
        if (strategy != null && !strategy.isBlank())
            all = filterByStrategy(all, strategy);

        var strat = strategy != null ? strategy : "value";
        all.sort(Comparator.comparingDouble((StockScore s) -> s.compositeFor(strat)).reversed());
        if (topN > 0 && all.size() > topN) all = new ArrayList<>(all.subList(0, topN));
        return all;
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════════

    private BatchRunStatus executeRun() {
        LocalDate today = com.jujin.harness.market.TimeUtils.nowCn();
        LOG.info("Batch scoring run started for {} (per-strategy: {})", today, SCORING_STRATEGIES);

        // 三策略各跑一轮 — 门禁/宇宙互斥（BSE 仅 value 排除、动量门禁仅 momentum），
        // 各自宇宙各自排序，不共用一轮结果。
        var byStrategy = new LinkedHashMap<String, List<StockScore>>();
        for (String s : SCORING_STRATEGIES) {
            if (cancelled) break;
            var policy = plugins != null
                ? com.jujin.harness.strategy.StrategyScoringPolicy.of(
                    ((com.jujin.harness.strategy.plugin.StrategyProvider) plugins.require(s))
                        .createStrategy())
                : com.jujin.harness.strategy.StrategyScoringPolicy.forProfile(
                    com.jujin.harness.strategy.ScoringProfile.require(s));
            byStrategy.put(s, scoreEngine.scoreAll(0, policy, () -> cancelled));
        }
        if (cancelled) {
            lastStatus = new BatchRunStatus(today, "cancelled",
                byStrategy.values().stream().mapToInt(List::size).sum(), 0, List.of(),
                countMap(byStrategy));
            return lastStatus;
        }

        // 持久化：scores_{strategy}.jsonl + legacy scores.jsonl（= value 副本，兼容旧读取）
        try {
            Files.createDirectories(batchDir(today));
            for (var e : byStrategy.entrySet())
                writeScores(scoresFile(today, e.getKey()), e.getValue());
            writeScores(scoresFile(today), byStrategy.getOrDefault("value", List.of()));

            // 更新 latest 符号链接
            updateLatest(today);

        } catch (IOException e) {
            LOG.error("Failed to persist batch scores: {}", e.getMessage());
        }

        // 自动生成荐股（各策略从各自宇宙挑）
        try {
            recommendationService.generate(byStrategy);
            LOG.info("Recommendations generated from per-strategy batch scores");
        } catch (Exception e) {
            LOG.warn("Failed to generate recommendations: {}", e.getMessage());
        }

        // Top 100 (用于快速预览，默认 value 口径)
        var scores = byStrategy.getOrDefault("value", List.of());
        int limit = Math.min(100, scores.size());
        var topPreview = scores.subList(0, limit);

        lastStatus = new BatchRunStatus(today, "completed",
            byStrategy.values().stream().mapToInt(List::size).sum(),
            limit, topPreview, countMap(byStrategy));
        LOG.info("Batch scoring done: {} (per-strategy {}), top {}",
            countMap(byStrategy), scores.size(), limit);
        return lastStatus;
    }

    private BatchRunStatus loadLatest() {
        var link = latestLink();
        if (!Files.exists(link)) {
            // 可能没有软链，直接查今天
            var todayScores = queryScores(com.jujin.harness.market.TimeUtils.nowCn(), 5, null);
            if (!todayScores.isEmpty())
                return new BatchRunStatus(com.jujin.harness.market.TimeUtils.nowCn(), "completed",
                    todayScores.size(), todayScores.size(), todayScores, Map.of("value", todayScores.size()));
            return new BatchRunStatus(com.jujin.harness.market.TimeUtils.nowCn(), "idle", 0, 0, List.of(), Map.of());
        }
        try {
            var target = Files.readSymbolicLink(link);
            var date = LocalDate.parse(target.toString());
            var top = queryScores(date, 5, null);
            var counts = new LinkedHashMap<String, Integer>();
            for (String s : SCORING_STRATEGIES)
                counts.put(s, queryScores(date, 0, s).size());
            return new BatchRunStatus(date, "completed", 0, top.size(), top, counts);
        } catch (Exception e) {
            return new BatchRunStatus(com.jujin.harness.market.TimeUtils.nowCn(), "idle", 0, 0, List.of(), Map.of());
        }
    }

    /** 读取一份评分文件（parse 失败行跳过）。 */
    private List<StockScore> readScores(Path file) {
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8).stream()
                .map(String::strip)
                .filter(l -> !l.isBlank())
                .map(this::parseScoreLine)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        } catch (IOException e) {
            LOG.warn("Failed to read scores file {}: {}", file, e.getMessage());
            return List.of();
        }
    }

    private void writeScores(Path file, List<StockScore> scores) throws IOException {
        var sb = new StringBuilder(Math.max(1, scores.size()) * 120);
        for (var s : scores)
            sb.append(JsonUtils.toJson(s.toJson())).append('\n');
        Files.writeString(file, sb.toString());
    }

    private static Map<String, Integer> countMap(Map<String, List<StockScore>> byStrategy) {
        var m = new LinkedHashMap<String, Integer>();
        for (var e : byStrategy.entrySet()) m.put(e.getKey(), e.getValue().size());
        return m;
    }

    private List<StockScore> filterByStrategy(List<StockScore> scores, String strategy) {
        return switch (strategy.toLowerCase()) {
            // 各策略筛选: 用该策略排名的 top 40% + 核心维度分不低于数据缺失中性值
            case "value" -> scores.stream()
                .filter(s -> s.fundamentalScore() >= 40)   // 有基本面数据或数据缺失中性
                .filter(s -> s.valueScore() >= 45)
                .collect(Collectors.toList());
            case "momentum" -> scores.stream()
                .filter(s -> s.techScore() >= 55)          // 动量必须技术面明显偏强
                .filter(s -> s.momentumScore() >= 50)
                .collect(Collectors.toList());
            case "garp", "growth" -> scores.stream()
                .filter(s -> s.fundamentalScore() >= 40 && s.techScore() >= 40)
                .filter(s -> s.garpScore() >= 50)
                .collect(Collectors.toList());
            default -> scores;
        };
    }

    private StockScore parseScoreLine(String json) {
        try {
            var obj = JsonUtils.parseObject(json);
            var parsed = StockScore.fromJson(obj);
            if (parsed != null && (parsed.valueScore() != 0 || parsed.momentumScore() != 0
                    || parsed.garpScore() != 0 || parsed.aiguScore() != 0)) {
                return parsed;
            }
            var code = nvl(obj.getString("code"), "");
            var name = nvl(obj.getString("name"), "");
            var industry = nvl(obj.getString("industry"), "");
            double ts = ndv(obj.getDouble("techScore"));
            double fs = ndv(obj.getDouble("fundamentalScore"));
            double ss = ndv(obj.getDouble("sentimentScore"));
            double fls = ndv(obj.getDouble("flowScore"));
            // 兼容新旧格式
            double vs = ndv(obj.getDouble("valueScore"));
            double ms = ndv(obj.getDouble("momentumScore"));
            double grs = ndv(obj.getDouble("garpScore"));
            // 旧格式没有风格分时，从旧 compositeScore 推算；旧 growthScore 合并到 garp
            if (vs == 0 && ms == 0 && grs == 0) {
                double old = ndv(obj.getDouble("compositeScore"));
                vs = ms = grs = old > 0 ? old : 50;
            }
            // 旧 growthScore 也合并到 garp
            if (grs == 0) grs = ndv(obj.getDouble("growthScore"));
            double vals = ndv(obj.getDouble("valuationScore"));
            double roadmap = obj.getDouble("roadmapStage") != null ? ndv(obj.getDouble("roadmapStage")) : 10;
            double aigu = obj.getDouble("aiguScore") != null ? ndv(obj.getDouble("aiguScore")) : 50;
            return new StockScore(code, name, industry, ts, fs, ss, fls, vs, ms, grs, vals, roadmap, aigu);
        } catch (Exception e) {
            return null;
        }
    }

    private static String nvl(String s, String def) { return s != null ? s : def; }
    private static double ndv(Double d) { return d != null ? d : 0; }

    // ═══════════════════════════════════════════════════════════════
    // 文件路径
    // ═══════════════════════════════════════════════════════════════

    private Path batchDir(LocalDate date) {
        return dataRoot.resolve("outputs/batch/" + date);
    }

    private Path scoresFile(LocalDate date) {
        return batchDir(date).resolve("scores.jsonl");
    }

    /** 分策略评分文件：scores_value.jsonl / scores_momentum.jsonl / scores_garp.jsonl。 */
    private Path scoresFile(LocalDate date, String strategy) {
        return batchDir(date).resolve("scores_" + strategy.toLowerCase() + ".jsonl");
    }

    private Path latestLink() {
        return dataRoot.resolve("outputs/batch/latest");
    }

    private void updateLatest(LocalDate date) throws IOException {
        var link = latestLink();
        var dir = batchDir(date);
        Files.createDirectories(link.getParent());
        if (Files.exists(link)) Files.delete(link);
        Files.createSymbolicLink(link, dir.getFileName());
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据模型
    // ═══════════════════════════════════════════════════════════════

    /** 一次批量运行的摘要（topScores 为默认 value 口径预览，各策略计数见 strategyCounts）。 */
    public record BatchRunStatus(
            LocalDate date,
            String status,
            int totalScored,
            int topCount,
            List<StockScore> topScores,
            Map<String, Integer> strategyCounts
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("date", date.toString());
            m.put("status", status);
            m.put("totalScored", totalScored);
            m.put("topCount", topCount);
            m.put("topScores", topScores.stream().map(StockScore::toJson).toList());
            m.put("strategyCounts", strategyCounts);
            return m;
        }
    }
}
