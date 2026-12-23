package com.jujin.harness.strategy.adapter;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.harness.strategy.StockScore;
import com.jujin.harness.strategy.StockScoreCodec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Persistence boundary for score caches (JSONL + analytics Parquet). */
public final class ScoreCacheStore {

    private static final Logger LOG = LoggerFactory.getLogger(ScoreCacheStore.class);
    /** 因子/排序逻辑变更时隔离旧缓存，避免回测悄悄继续使用旧权重。 */
    // v19：QFQ 改 asOf 锚定 + 评分缓存键纳入标定/宇宙/分类与瞬时数据指纹。
    public static final String VERSION = "v19";

    private ScoreCacheStore() {}

    /** 每次使用按当前 DataLayout 动态解析，避免类先加载后模块级沙箱切换冲突。 */
    static Path dir() {
        return com.jujin.harness.kernel.DataLayout.outputsDir().resolve("score-cache");
    }

    /** 清理已被当前版本淘汰的缓存文件（版本 < VERSION 且不在 legacy 迁移白名单）。 */
    public static int cleanupStaleScoreCaches() {
        int deleted = 0;
        try {
            Path cacheRoot = dir();
            if (!Files.exists(cacheRoot)) return 0;
            try (var files = Files.list(cacheRoot)) {
                for (var f : (Iterable<Path>) files::iterator) {
                    String name = f.getFileName().toString();
                    if (!name.endsWith(".jsonl")) continue;
                    int us = name.indexOf('_');
                    if (us <= 0) continue;
                    String sid = name.substring(0, us);
                    String version = name.substring(us + 1);
                    int us2 = version.indexOf('_');
                    if (us2 > 0) version = version.substring(0, us2);
                    if (version.startsWith("v")) {
                        if (version.equals(VERSION)) continue;
                        if (version.compareTo(VERSION) < 0 && isLegacyPrefix(sid)) continue;
                    } else if (isLegacyPrefix(sid)) continue;
                    try { Files.deleteIfExists(f); deleted++; } catch (IOException ignored) {}
                }
            }
            Path customDir = cacheRoot.resolve("custom");
            if (Files.isDirectory(customDir)) {
                try (var files = Files.list(customDir)) {
                    for (var f : (Iterable<Path>) files::iterator) {
                        String name = f.getFileName().toString();
                        if (!name.endsWith(".jsonl")) continue;
                        int us = name.indexOf('_');
                        String version = us > 0 ? name.substring(0, us) : "";
                        if (version.equals(VERSION)) continue;
                        try { Files.deleteIfExists(f); deleted++; } catch (IOException ignored) {}
                    }
                }
            }
        } catch (IOException e) {
            LOG.warn("Score-cache cleanup failed: {}", e.getMessage());
        }
        return deleted;
    }

    private static boolean isLegacyPrefix(String sid) {
        return "value".equals(sid);
    }

    /** 从分析层 score_cache Parquet 读取；数据集不可用/无行返回 null（调用方回退 JSONL）。 */
    static List<StockScore> loadFromAnalytics(String strategyId, String cacheVersion,
                                                String profileFp, String cacheVariant,
                                                LocalDate asOf) {
        var reader = DuckDbAnalyticsReader.fromEnvironment();
        if (reader == null) return null;
        try {
            var rows = reader.scoreCacheRows(strategyId, cacheVersion, profileFp,
                cacheVariant, asOf);
            if (rows == null || rows.isEmpty()) return null;
            var out = new ArrayList<StockScore>(rows.size());
            for (var r : rows) {
                var obj = JsonUtils.parseObject(JsonUtils.toJson(r));
                var score = StockScoreCodec.fromJson(obj, true);
                if (score == null) throw new IllegalArgumentException("ScoreCacheEntry 解析为空");
                out.add(score);
            }
            return out;
        } catch (Exception e) {
            LOG.warn("Failed to load analytics score cache {}@{}: {}", strategyId, asOf,
                e.getMessage());
            return null;
        }
    }

    static List<StockScore> load(Path file) {
        try {
            var scores = new ArrayList<StockScore>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                var o = JsonUtils.parseObject(line);
                if (o == null) throw new IllegalArgumentException("空 JSON");
                var ss = StockScoreCodec.fromJson(o, true);
                if (ss == null) throw new IllegalArgumentException("code 缺失或 StockScore 解析为空");
                scores.add(ss);
            }
            return scores;
        } catch (IOException | RuntimeException e) {
            LOG.warn("Failed to load score cache {}: {}", file, e.getMessage());
            return List.of();
        }
    }

    static void save(Path file, List<StockScore> scores) {
        try {
            Files.createDirectories(file.getParent());
            var sb = new StringBuilder();
            for (var s : scores) sb.append(JsonUtils.toJson(s.toJson())).append('\n');
            com.jujin.harness.kernel.AtomicWrite.write(file, sb.toString());
        } catch (IOException e) {
            LOG.warn("Failed to save score cache {}: {}", file, e.getMessage());
        }
    }
}
