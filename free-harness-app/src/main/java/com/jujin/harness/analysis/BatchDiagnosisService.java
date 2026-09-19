package com.jujin.harness.analysis;

import com.jujin.harness.strategy.BatchScoreEngine;
import com.jujin.harness.strategy.RecommendationService;
import com.jujin.harness.strategy.StockScore;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.format.DateTimeFormatter;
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
    private final Path appDir;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile boolean cancelled;

    private volatile BatchRunStatus lastStatus;

    @Inject
    public BatchDiagnosisService(@Inject("appDir") Path appDir, BatchScoreEngine scoreEngine,
                                  RecommendationService recommendationService) {
        this.appDir = appDir;
        this.scoreEngine = scoreEngine;
        this.recommendationService = recommendationService;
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
     */
    public BatchRunStatus run() {
        if (!running.compareAndSet(false, true)) {
            LOG.warn("Batch diagnosis already running");
            return lastStatus != null ? lastStatus
                : new BatchRunStatus(LocalDate.now(), "idle", 0, 0, List.of());
        }
        cancelled = false;
        try {
            return executeRun();
        } finally {
            running.set(false);
        }
    }

    /** 获取最近一次运行的状态。 */
    public BatchRunStatus getLastStatus() {
        if (lastStatus != null) return lastStatus;
        return loadLatest();
    }

    /**
     * 查询指定日期的评分结果。
     *
     * @param date     日期
     * @param topN     返回前 N 名（0 = 全部）
     * @param strategy 策略筛选: "value"|"momentum"|"growth"|"garp"|null
     */
    public List<StockScore> queryScores(LocalDate date, int topN, String strategy) {
        var file = scoresFile(date);
        if (!Files.exists(file)) return List.of();

        try {
            var all = Files.readAllLines(file, StandardCharsets.UTF_8).stream()
                .map(String::strip)
                .filter(l -> !l.isBlank())
                .map(this::parseScoreLine)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());

            if (strategy != null && !strategy.isBlank())
                all = filterByStrategy(all, strategy);

            var strat = strategy != null ? strategy : "value";
            all.sort(Comparator.comparingDouble((StockScore s) -> s.compositeFor(strat)).reversed());
            if (topN > 0 && all.size() > topN) all = new ArrayList<>(all.subList(0, topN));
            return all;

        } catch (IOException e) {
            LOG.warn("Failed to query scores for {}: {}", date, e.getMessage());
            return List.of();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════════

    private BatchRunStatus executeRun() {
        LocalDate today = LocalDate.now();
        LOG.info("Batch scoring run started for {}", today);

        var scores = scoreEngine.scoreAll(0, "value", () -> cancelled);
        if (cancelled) {
            lastStatus = new BatchRunStatus(today, "cancelled", scores.size(), 0, List.of());
            return lastStatus;
        }

        // 持久化
        try {
            Files.createDirectories(batchDir(today));
            var sb = new StringBuilder(scores.size() * 120);
            for (var s : scores)
                sb.append(JsonUtils.stringify(s.toJson())).append('\n');
            Files.writeString(scoresFile(today), sb.toString());

            // 更新 latest 符号链接
            updateLatest(today);

        } catch (IOException e) {
            LOG.error("Failed to persist batch scores: {}", e.getMessage());
        }

        // 自动生成荐股
        try {
            recommendationService.generate(scores);
            LOG.info("Recommendations generated from batch scores");
        } catch (Exception e) {
            LOG.warn("Failed to generate recommendations: {}", e.getMessage());
        }

        // Top 100 (用于快速预览)
        int limit = Math.min(100, scores.size());
        var topPreview = scores.subList(0, limit);

        lastStatus = new BatchRunStatus(today, "completed", scores.size(), limit, topPreview);
        LOG.info("Batch scoring done: {} stocks scored, top {}", scores.size(), limit);
        return lastStatus;
    }

    private BatchRunStatus loadLatest() {
        var link = latestLink();
        if (!Files.exists(link)) {
            // 可能没有软链，直接查今天
            var todayScores = queryScores(LocalDate.now(), 5, null);
            if (!todayScores.isEmpty())
                return new BatchRunStatus(LocalDate.now(), "completed",
                    todayScores.size(), todayScores.size(), todayScores);
            return new BatchRunStatus(LocalDate.now(), "idle", 0, 0, List.of());
        }
        try {
            var target = Files.readSymbolicLink(link);
            var date = LocalDate.parse(target.toString());
            var top = queryScores(date, 5, null);
            return new BatchRunStatus(date, "completed", 0, top.size(), top);
        } catch (Exception e) {
            return new BatchRunStatus(LocalDate.now(), "idle", 0, 0, List.of());
        }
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
        return appDir.resolve("outputs/batch/" + date);
    }

    private Path scoresFile(LocalDate date) {
        return batchDir(date).resolve("scores.jsonl");
    }

    private Path latestLink() {
        return appDir.resolve("outputs/batch/latest");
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

    /** 一次批量运行的摘要。 */
    public record BatchRunStatus(
            LocalDate date,
            String status,
            int totalScored,
            int topCount,
            List<StockScore> topScores
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("date", date.toString());
            m.put("status", status);
            m.put("totalScored", totalScored);
            m.put("topCount", topCount);
            m.put("topScores", topScores.stream().map(StockScore::toJson).toList());
            return m;
        }
    }
}
