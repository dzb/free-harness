package com.jujin.agent.analysis;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.StockIdentity;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * JSONL storage for diagnosis history with per-style support
 *
 * <p>Supports storing diagnosis results per investStyle:
 * - File naming: {market}_{investStyle}.jsonl
 * - Each diagnosis includes its investStyle
 * - Enables querying by style for recommendations
 */
public final class DiagnosisStoreV2 {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisStoreV2.class);

    private static final List<String> INVEST_STYLES = List.of(
        "value", "momentum", "garp", "quant"
    );

    private final Path baseDir;

    public DiagnosisStoreV2(@Inject("appDir") Path baseDir) {
        this.baseDir = baseDir.resolve("diagnosis");
        try {
            Files.createDirectories(this.baseDir);
        } catch (IOException e) {
            LOG.error("Failed to create diagnosis directory", e);
        }
    }

    /**
     * Save diagnosis result with investStyle
     */
    public void save(DiagnosisResult result, Market market, String investStyle) {
        String filename = investStyle != null && !investStyle.isBlank()
            ? market.name() + "_" + investStyle + ".jsonl"
            : market.name() + ".jsonl";
        Path file = baseDir.resolve(filename);

        try {
            var json = serializeResult(result, investStyle);
            String line = JsonUtils.stringify(json) + "\n";
            Files.writeString(file, line,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
            LOG.debug("Saved diagnosis: {} {} style={}", result.ticker(), market, investStyle);
        } catch (IOException e) {
            LOG.error("Failed to save diagnosis: {}", result.ticker(), e);
        }
    }

    /**
     * Save diagnosis result (backward compatible, uses default style)
     */
    public void save(DiagnosisResult result, Market market) {
        save(result, market, "value");
    }

    /**
     * Load recent diagnosis results by style
     */
    public List<Map<String, Object>> loadByStyle(Market market, String investStyle, int limit) {
        String filename = investStyle != null && !investStyle.isBlank()
            ? market.name() + "_" + investStyle + ".jsonl"
            : market.name() + ".jsonl";
        Path file = baseDir.resolve(filename);

        List<Map<String, Object>> results = new ArrayList<>();
        if (!Files.exists(file)) return results;

        try {
            var lines = Files.readAllLines(file);
            // Read from end, most recent first
            for (int i = lines.size() - 1; i >= 0 && results.size() < limit; i--) {
                String line = lines.get(i).strip();
                if (line.isBlank()) continue;

                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    var m = parseEntry(obj, investStyle);
                    results.add(m);
                } catch (Exception e) {
                    LOG.warn("Failed to parse line: {}", line);
                }
            }
        } catch (IOException e) {
            LOG.error("Failed to load diagnosis by style: {}", investStyle, e);
        }

        return results;
    }

    /**
     * Load latest diagnosis for specific stock and style
     */
    /** StockIdentity 重载。 */
    public Optional<Map<String, Object>> loadLatest(StockIdentity stock, String investStyle) {
        return loadLatest(stock.code(), stock.market(), investStyle);
    }

    public Optional<Map<String, Object>> loadLatest(String code, Market market, String investStyle) {
        String filename = investStyle != null && !investStyle.isBlank()
            ? market.name() + "_" + investStyle + ".jsonl"
            : market.name() + ".jsonl";
        Path file = baseDir.resolve(filename);

        if (!Files.exists(file)) return Optional.empty();

        try {
            var lines = Files.readAllLines(file);
            // Search from end
            for (int i = lines.size() - 1; i >= 0; i--) {
                String line = lines.get(i).strip();
                if (line.isBlank()) continue;

                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    if (code.equalsIgnoreCase(obj.getString("code"))) {
                        var m = parseEntry(obj, investStyle);
                        return Optional.of(m);
                    }
                } catch (Exception e) {
                    LOG.warn("Failed to parse line: {}", line);
                }
            }
        } catch (IOException e) {
            LOG.error("Failed to load diagnosis: {} {}", code, investStyle, e);
        }

        return Optional.empty();
    }

    /**
     * Check if diagnosis exists for today.
     */
    public boolean existsToday(String code, Market market, String investStyle) {
        String today = LocalDate.now().format(DateTimeFormatter.ISO_DATE);
        Optional<Map<String, Object>> latest = loadLatest(code, market, investStyle);
        return latest.isPresent() && today.equals(latest.get().get("date"));
    }

    /**
     * Return cached result if today's diagnosis exists with a matching change fingerprint,
     * meaning no new data or logic changes since it was generated.
     */
    public Optional<Map<String, Object>> findCached(String code, Market market,
                                                     String investStyle, String fingerprint) {
        String today = LocalDate.now().format(DateTimeFormatter.ISO_DATE);
        Optional<Map<String, Object>> latest = loadLatest(code, market, investStyle);
        if (latest.isEmpty()) return Optional.empty();
        Map<String, Object> entry = latest.get();
        if (!today.equals(entry.get("date"))) return Optional.empty();
        String cachedFp = (String) entry.get("_fingerprint");
        if (cachedFp != null && cachedFp.equals(fingerprint)) {
            return latest;
        }
        return Optional.empty();
    }

    /**
     * Save diagnosis result with change fingerprint for cache invalidation.
     */
    public void save(DiagnosisResult result, Market market, String investStyle, String fingerprint) {
        String filename = investStyle != null && !investStyle.isBlank()
            ? market.name() + "_" + investStyle + ".jsonl"
            : market.name() + ".jsonl";
        Path file = baseDir.resolve(filename);

        try {
            var json = serializeResult(result, investStyle);
            json.put("_fingerprint", fingerprint);
            String line = JsonUtils.stringify(json) + "\n";
            Files.writeString(file, line,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND);
            LOG.debug("Saved diagnosis: {} {} style={} fp={}", result.ticker(), market, investStyle,
                fingerprint != null ? fingerprint.substring(0, 8) : "null");
        } catch (IOException e) {
            LOG.error("Failed to save diagnosis: {}", result.ticker(), e);
        }
    }

    /**
     * Load recent diagnosis for specific stock
     */
    // ═══════════════════════════════════════════════════════
    // 兼容 V1 的接口方法（不指定风格，扫描全部文件）
    // ═══════════════════════════════════════════════════════

    /** V1 兼容：查询股票的诊断历史（扫描所有风格文件） */
    public List<Map<String, Object>> query(String code, int limit) {
        var results = new ArrayList<Map<String, Object>>();

        // 扫描 CN 风格文件
        for (String style : INVEST_STYLES) {
            results.addAll(loadRecent(code, Market.CN, style, limit - results.size()));
            if (results.size() >= limit) return results;
        }
        // 扫描无风格文件
        results.addAll(loadRecent(code, Market.CN, null, limit - results.size()));
        if (results.size() >= limit) return results;

        // 按时间戳倒序
        results.sort((a, b) -> {
            String ta = (String) a.getOrDefault("timestamp", "");
            String tb = (String) b.getOrDefault("timestamp", "");
            return tb.compareTo(ta);
        });

        return results.size() > limit ? results.subList(0, limit) : results;
    }

    /** V1 兼容：按日期范围查询 */
    public List<Map<String, Object>> queryRange(LocalDate from, LocalDate to, int limit) {
        var results = new ArrayList<Map<String, Object>>();

        for (String style : INVEST_STYLES) {
            String filename = "CN_" + style + ".jsonl";
            results.addAll(queryRangeFromFile(filename, from, to, limit - results.size()));
            if (results.size() >= limit) return results;
        }

        results.sort((a, b) -> {
            String ta = (String) a.getOrDefault("timestamp", "");
            String tb = (String) b.getOrDefault("timestamp", "");
            return tb.compareTo(ta);
        });

        return results.size() > limit ? results.subList(0, limit) : results;
    }

    // ═══════════════════════════════════════════════════════
    // 原 V2 接口
    // ═══════════════════════════════════════════════════════

    public List<Map<String, Object>> loadRecent(String code, Market market, int limit) {
        return loadRecent(code, market, null, limit);
    }

    public List<Map<String, Object>> loadRecent(String code, Market market, String investStyle, int limit) {
        String filename = investStyle != null && !investStyle.isBlank()
            ? market.name() + "_" + investStyle + ".jsonl"
            : market.name() + ".jsonl";
        Path file = baseDir.resolve(filename);

        List<Map<String, Object>> results = new ArrayList<>();
        if (!Files.exists(file)) return results;

        try {
            var lines = Files.readAllLines(file);
            for (int i = lines.size() - 1; i >= 0 && results.size() < limit; i--) {
                String line = lines.get(i).strip();
                if (line.isBlank()) continue;

                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    if (code.equals(obj.getString("code"))) {
                        var m = parseEntry(obj, investStyle);
                        results.add(m);
                    }
                } catch (Exception e) {
                    LOG.warn("Failed to parse line: {}", line);
                }
            }
        } catch (IOException e) {
            LOG.warn("Failed to read diagnosis history: {}", e.getMessage());
        }
        return results;
    }

    /** 扫描单个文件按日期范围查询 */
    private List<Map<String, Object>> queryRangeFromFile(String filename, LocalDate from, LocalDate to, int limit) {
        var results = new ArrayList<Map<String, Object>>();
        Path file = baseDir.resolve(filename);
        if (!Files.exists(file)) return results;

        try {
            var lines = Files.readAllLines(file);
            for (int i = lines.size() - 1; i >= 0 && results.size() < limit; i--) {
                String line = lines.get(i).strip();
                if (line.isBlank()) continue;

                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    LocalDate d = LocalDate.parse(obj.getString("date"));
                    if (!d.isBefore(from) && !d.isAfter(to)) {
                        results.add(parseEntry(obj, null));
                    }
                } catch (Exception e) {
                    LOG.warn("Failed to parse line: {}", line);
                }
            }
        } catch (IOException e) {
            LOG.warn("Failed to read {}: {}", filename, e.getMessage());
        }
        return results;
    }

    private Map<String, Object> serializeResult(DiagnosisResult r, String investStyle) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", r.ticker());
        m.put("name", r.tickerName() != null ? r.tickerName() : "");
        m.put("date", r.date());
        m.put("decision", r.decision().name());
        m.put("confidence", r.confidence().intValue());
        m.put("position", r.position().intValue());
        m.put("timestamp", Instant.now().toString());
        m.put("reasoning", r.reasoning() != null ? r.reasoning() : "");
        if (investStyle != null && !investStyle.isBlank()) {
            m.put("investStyle", investStyle);
        }
        return m;
    }

    private Map<String, Object> parseEntry(JsonObject obj, String investStyle) {
        var m = new LinkedHashMap<String, Object>();
        m.put("code", obj.getString("code"));
        m.put("name", obj.getString("name"));
        m.put("date", obj.getString("date"));
        m.put("decision", obj.getString("decision"));
        m.put("confidence", obj.getInt("confidence"));
        m.put("position", obj.getInt("position"));
        m.put("reasoning", obj.getString("reasoning"));
        m.put("timestamp", obj.getString("timestamp"));
        if (investStyle != null) {
            m.put("investStyle", investStyle);
        }
        return m;
    }
}
