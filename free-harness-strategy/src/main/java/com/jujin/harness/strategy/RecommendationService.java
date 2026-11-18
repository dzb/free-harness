package com.jujin.harness.strategy;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * 每日荐股服务 — 基于批量评分结果，按策略输出荐股。
 *
 * <p>从 outputs/batch/latest/scores.jsonl 读取评分，
 * 按 value/momentum/garp 三种策略各选 Top N，
 * 生成推荐理由并持久化到 outputs/recommendations/。
 *
 * <p>不依赖 LLM，纯评分驱动。
 */
public final class RecommendationService {

    private static final Logger LOG = LoggerFactory.getLogger(RecommendationService.class);

    private final Path dataRoot;

    /** 每种策略推荐几只。 */
    private static final int TOP_PER_STRATEGY = 10;

    /** 综合荐股总条数。 */
    private static final int TOP_OVERALL = 10;

    @Inject
    public RecommendationService(@Inject("dataRoot") Path dataRoot) {
        this.dataRoot = dataRoot;
    }

    // ═══════════════════════════════════════════════════════════════
    // 公开 API
    // ═══════════════════════════════════════════════════════════════

    /**
     * 基于最新评分生成每日荐股（单宇宙兼容入口：三策略共用同一份评分）。
     *
     * @param scores 当日全量评分（按需传入 null 则自动从文件读）
     * @return 荐股结果摘要
     */
    public DailyRecommendation generate(List<StockScore> scores) {
        if (scores == null || scores.isEmpty()) {
            scores = loadLatestScores();
        }
        if (scores == null || scores.isEmpty()) {
            LOG.warn("No scores available for recommendation");
            return new DailyRecommendation(com.jujin.harness.market.TimeUtils.nowCn(), "no_data", List.of(), List.of());
        }
        var m = new LinkedHashMap<String, List<StockScore>>();
        m.put("value", scores);
        m.put("momentum", scores);
        m.put("garp", scores);
        return generate(m);
    }

    /**
     * 基于分策略独立评分生成每日荐股 — 每个策略从各自宇宙（各自 gate/排序）挑 Top N，
     * 综合榜按个股在三策略中的得分均值排。
     *
     * @param byStrategy 策略名 → 该策略独立评分全量（null/空时回退单宇宙逻辑）
     * @return 荐股结果摘要
     */
    public DailyRecommendation generate(Map<String, List<StockScore>> byStrategy) {
        LocalDate today = com.jujin.harness.market.TimeUtils.nowCn();

        List<StockScore> fallback = null;
        if (byStrategy == null || byStrategy.isEmpty()) {
            fallback = loadLatestScores();
            if (fallback.isEmpty()) {
                LOG.warn("No scores available for recommendation");
                return new DailyRecommendation(today, "no_data", List.of(), List.of());
            }
        }
        var valueScores = byStrategy != null && byStrategy.get("value") != null
            ? byStrategy.get("value") : fallback;
        var momentumScores = byStrategy != null && byStrategy.get("momentum") != null
            ? byStrategy.get("momentum") : fallback;
        var garpScores = byStrategy != null && byStrategy.get("garp") != null
            ? byStrategy.get("garp") : fallback;

        // 1. 按三种策略各自宇宙生成荐股
        var valuePicks     = pickByStrategy(valueScores,    "value",     TOP_PER_STRATEGY);
        var momentumPicks  = pickByStrategy(momentumScores, "momentum",  TOP_PER_STRATEGY);
        var garpPicks      = pickByStrategy(garpScores,     "garp",      TOP_PER_STRATEGY);

        // 2. 综合荐股 Top 10（按三种风格平均分排序，避免动量分天然偏高）
        var allPicks = new ArrayList<StockRecommendation>();
        allPicks.addAll(valuePicks);
        allPicks.addAll(momentumPicks);
        allPicks.addAll(garpPicks);
        // 去重，按三种风格分的均值排序
        var deduped = new LinkedHashMap<String, StockRecommendation>();
        var sumScores = new HashMap<String, Double>();
        var cntMap = new HashMap<String, Integer>();
        for (var pick : allPicks) {
            sumScores.merge(pick.code(), pick.score(), Double::sum);
            cntMap.merge(pick.code(), 1, Integer::sum);
            deduped.putIfAbsent(pick.code(), pick);
        }
        var overallList = new ArrayList<>(deduped.values().stream()
            .sorted(Comparator.comparingDouble(
                (StockRecommendation p) -> -sumScores.getOrDefault(p.code(), 0.0)
                    / cntMap.getOrDefault(p.code(), 1)))
            .limit(TOP_OVERALL)
            .toList());
        // 重设 rank 为 1-10
        for (int i = 0; i < overallList.size(); i++) {
            var s = overallList.get(i);
            overallList.set(i, new StockRecommendation(s.code(), s.name(), s.industry(),
                s.strategy(), s.score(), s.signal(), s.reason(), i + 1,
                s.techScore(), s.fundamentalScore(), s.sentimentScore(), s.flowScore()));
        }
        var overall = List.copyOf(overallList);

        var result = new DailyRecommendation(today, "ready", overall, List.of(
            new StrategyPicks("value",    valuePicks),
            new StrategyPicks("momentum", momentumPicks),
            new StrategyPicks("garp",     garpPicks)
        ));

        // 3. 持久化（审计日志记三宇宙并集，按代码去重）
        var union = new LinkedHashMap<String, StockScore>();
        for (var list : List.of(valueScores, momentumScores, garpScores))
            for (var s : list) union.putIfAbsent(s.code(), s);
        persist(result, new ArrayList<>(union.values()));

        LOG.info("Recommendations generated: {} overall, {}/{}/{} per strategy",
            overall.size(), valuePicks.size(), momentumPicks.size(), garpPicks.size());
        return result;
    }

    /** 获取最新荐股。 */
    public DailyRecommendation getLatest() {
        var file = recommendationsFile(com.jujin.harness.market.TimeUtils.nowCn());
        if (!Files.exists(file)) {
            // 尝试昨天
            file = recommendationsFile(com.jujin.harness.market.TimeUtils.nowCn().minusDays(1));
        }
        if (!Files.exists(file)) return null;
        try {
            return parseRecommendation(Files.readString(file));
        } catch (Exception e) {
            LOG.warn("Failed to load recommendations: {}", e.getMessage());
            return null;
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 内部
    // ═══════════════════════════════════════════════════════════════

    private List<StockRecommendation> pickByStrategy(List<StockScore> scores, String strategy, int topN) {
        var filtered = scores.stream()
            .filter(s -> s.compositeFor(strategy) >= 45)
            .sorted(Comparator.comparingDouble((StockScore s) -> s.compositeFor(strategy)).reversed())
            .limit(topN)
            .toList();

        int rank = 1;
        var result = new ArrayList<StockRecommendation>();
        for (var s : filtered) {
            double cs = s.compositeFor(strategy);
            result.add(new StockRecommendation(
                s.code(), s.name(), s.industry(), strategy,
                round(cs),
                generateSignal(strategy, cs, s),
                generateReason(strategy, s),
                rank++,
                s.techScore(), s.fundamentalScore(), s.sentimentScore(), s.flowScore()
            ));
        }
        return result;
    }

    /** 根据策略+得分生成推荐信号。 */
    private static String generateSignal(String strategy, double score, StockScore s) {
        if (score >= 70) return "BUY";
        if (score >= 60) return "OVERWEIGHT";
        if (score >= 50) return "HOLD";
        if (score >= 40) return "UNDERWEIGHT";
        return "SELL";
    }

    /** 根据得分维度生成一句话推荐理由。 */
    private static String generateReason(String strategy, StockScore s) {
        var parts = new ArrayList<String>();
        if (s.techScore() >= 70) parts.add("技术面强势");
        else if (s.techScore() >= 55) parts.add("技术面偏强");
        else if (s.techScore() <= 30) parts.add("技术面偏弱");

        if (s.fundamentalScore() >= 70) parts.add("基本面优秀");
        else if (s.fundamentalScore() >= 55) parts.add("基本面稳健");
        else if (s.fundamentalScore() <= 30) parts.add("基本面薄弱");

        if (s.sentimentScore() >= 65) parts.add("市场关注度高");
        else if (s.sentimentScore() <= 35) parts.add("关注度偏低");

        String styleLabel = switch (strategy) {
            case "value" -> "价值型";
            case "momentum" -> "动量型";
            case "garp" -> "成长型";
            default -> strategy;
        };

        if (parts.isEmpty()) return styleLabel + "评分中性";
        return styleLabel + ": " + String.join("，", parts);
    }

    /** 从文件加载最新评分。 */
    private List<StockScore> loadLatestScores() {
        var link = dataRoot.resolve("outputs/batch/latest");
        if (!Files.exists(link)) return List.of();
        try {
            var dateDir = Files.readSymbolicLink(link);
            var scoresFile = dataRoot.resolve("outputs/batch").resolve(dateDir).resolve("scores.jsonl");
            if (!Files.exists(scoresFile)) return List.of();
            var all = Files.readAllLines(scoresFile);
            return all.stream()
                .map(String::strip)
                .filter(l -> !l.isBlank())
                .map(this::parseScoreLine)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        } catch (Exception e) {
            LOG.warn("Failed to load scores: {}", e.getMessage());
            return List.of();
        }
    }

    private StockScore parseScoreLine(String json) {
        try {
            var obj = JsonUtils.parseObject(json);
            return new StockScore(
                nvl(obj.getString("code"), ""),
                nvl(obj.getString("name"), ""),
                nvl(obj.getString("industry"), ""),
                ndv(obj.getDouble("techScore")),
                ndv(obj.getDouble("fundamentalScore")),
                ndv(obj.getDouble("sentimentScore")),
                ndv(obj.getDouble("flowScore")),
                ndv(obj.getDouble("valueScore")),
                ndv(obj.getDouble("momentumScore")),
                ndv(obj.getDouble("garpScore")),
                ndv(obj.getDouble("valuationScore")),
                obj.getDouble("roadmapStage") != null ? obj.getDouble("roadmapStage") : 10,
                obj.getDouble("aiguScore") != null ? ndv(obj.getDouble("aiguScore")) : 50);
        } catch (Exception e) {
            return null;
        }
    }

    /** 持久化荐股。 */
    private void persist(DailyRecommendation rec, List<StockScore> scores) {
        try {
            var dir = dataRoot.resolve("outputs/recommendations");
            Files.createDirectories(dir);
            var json = JsonUtils.toJson(rec.toJson());
            Files.writeString(dir.resolve("daily.jsonl"),
                json + "\n", java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND);
            // 同时覆盖 today.json（前端快速读取用）
            Files.writeString(dir.resolve("today.json"), json);
        } catch (IOException e) {
            LOG.warn("Failed to persist recommendations: {}", e.getMessage());
        }
    }

    private DailyRecommendation parseRecommendation(String json) {
        var obj = JsonUtils.parseObject(json);
        var date = LocalDate.parse(obj.getString("date"));
        var status = nvl(obj.getString("status"), "");
        var overallArr = obj.getArray("overall");
        var overall = new ArrayList<StockRecommendation>();
        if (overallArr != null) {
            for (int i = 0; i < overallArr.size(); i++)
                overall.add(parseRec(overallArr.getObject(i)));
        }
        var strategiesArr = obj.getArray("strategies");
        var strategies = new ArrayList<StrategyPicks>();
        if (strategiesArr != null) {
            for (int i = 0; i < strategiesArr.size(); i++) {
                var so = strategiesArr.getObject(i);
                if (so == null) continue;
                var name = nvl(so.getString("strategy"), "");
                var picksArr = so.getArray("picks");
                var picks = new ArrayList<StockRecommendation>();
                if (picksArr != null) {
                    for (int j = 0; j < picksArr.size(); j++)
                        picks.add(parseRec(picksArr.getObject(j)));
                }
                strategies.add(new StrategyPicks(name, picks));
            }
        }
        return new DailyRecommendation(date, status, overall, strategies);
    }

    private StockRecommendation parseRec(JsonObject obj) {
        Integer rank = obj.getInt("rank");
        return new StockRecommendation(
            nvl(obj.getString("code"),""), nvl(obj.getString("name"),""),
            nvl(obj.getString("industry"),""), nvl(obj.getString("strategy"),""),
            ndv(obj.getDouble("score")), nvl(obj.getString("signal"), "HOLD"),
            nvl(obj.getString("reason"), ""),
            rank != null ? rank : 0,
            ndv(obj.getDouble("techScore")), ndv(obj.getDouble("fundamentalScore")),
            ndv(obj.getDouble("sentimentScore")), ndv(obj.getDouble("flowScore")));
    }

    private static double round(double v) {
        return new java.math.BigDecimal(v).setScale(1, java.math.RoundingMode.HALF_UP).doubleValue();
    }
    private static String nvl(String s, String def) { return s != null ? s : def; }
    private static double ndv(Double d) { return d != null ? d : 0; }
    private Path recommendationsFile(LocalDate date) {
        return dataRoot.resolve("outputs/recommendations/today.json");
    }

    // ═══════════════════════════════════════════════════════════════
    // 数据模型
    // ═══════════════════════════════════════════════════════════════

    /** 每日荐股。 */
    public record DailyRecommendation(
            LocalDate date,
            String status,        // "ready" | "no_data"
            List<StockRecommendation> overall,
            List<StrategyPicks> strategies
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("date", date.toString());
            m.put("status", status);
            m.put("overall", overall.stream().map(StockRecommendation::toJson).toList());
            m.put("strategies", strategies.stream().map(StrategyPicks::toJson).toList());
            return m;
        }
    }

    /** 单只股票推荐。 */
    public record StockRecommendation(
            String code,
            String name,
            String industry,
            String strategy,
            double score,
            String signal,     // BUY / OVERWEIGHT / HOLD / UNDERWEIGHT / SELL
            String reason,
            int rank,
            double techScore,
            double fundamentalScore,
            double sentimentScore,
            double flowScore
    ) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("code", code); m.put("name", name);
            m.put("industry", industry); m.put("strategy", strategy);
            m.put("score", score); m.put("signal", signal);
            m.put("reason", reason); m.put("rank", rank);
            m.put("techScore", techScore);
            m.put("fundamentalScore", fundamentalScore);
            return m;
        }
    }

    /** 某策略的一组荐股。 */
    public record StrategyPicks(String strategy, List<StockRecommendation> picks) {
        public Map<String, Object> toJson() {
            var m = new LinkedHashMap<String, Object>();
            m.put("strategy", strategy);
            m.put("picks", picks.stream().map(StockRecommendation::toJson).toList());
            return m;
        }
    }
}
