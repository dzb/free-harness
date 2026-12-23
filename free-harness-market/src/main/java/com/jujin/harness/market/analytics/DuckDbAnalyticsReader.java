package com.jujin.harness.market.analytics;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.Row;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.minute.MinuteBar;
import com.jujin.harness.market.minute.MinutePeriod;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.CorporateEventStore;
import com.jujin.harness.market.store.FinDataEntity;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.IndustryHistoryStore;
import com.jujin.harness.market.store.MacroStore;
import com.jujin.harness.market.store.IndexKLineStore;
import com.jujin.harness.market.store.ResearchReportStore;
import com.jujin.harness.market.store.StockEnrichmentStore;
import com.jujin.harness.market.store.KLineStore;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * DuckDB 分析层只读适配器（Parquet 分区 + manifest）。
 *
 * <p>仅当 {@code analytics.duckdb.enabled} 为 true 或 auto（默认 auto：分析层
 * {@link DataLayout#analyticsDir()} 存在 manifest.json）时启用；读取失败由调用方
 * （KLineStore / FundamentalsStore / AdjustmentFactorStore）自动回退 SQLite。
 * 写入始终走 SQLite——分析层是派生副本。
 *
 * <p>DuckDB 通过 JDBC 嵌入式内存连接池（有界惰性，默认 4 条连接）直接读 {@code read_parquet}；
 * 不创建共享 .duckdb 文件，不依赖 sqlite 扩展。按查询日期范围附加 hive {@code year} 过滤，
 * DuckDB 在扫描规划阶段按年分区裁剪 Parquet 文件；并发读取由独立连接并行执行。
 */
public final class DuckDbAnalyticsReader {

    private static final Logger LOG = LoggerFactory.getLogger(DuckDbAnalyticsReader.class);
    public static final String ENABLED_PROP = "analytics.duckdb.enabled";
    public static final String DIR_PROP = "analytics.duckdb.dir";

    private static final String FORMAT = "free-harness-analytics";
    private static final long LAYER_VERSION = 1;
    /** 分区内容哈希校验缓存：key=路径|大小|mtime|期望 sha，避免多个 Store 重复读大文件。 */
    private static final ConcurrentMap<String, Boolean> HASH_CACHE = new ConcurrentHashMap<>();
    /** 共享 reader 实例：按 root + 源 Database 身份 + auto/forced 模式复用，避免每 Store 各起一个 DuckDB 引擎。 */
    private static final ConcurrentMap<String, DuckDbAnalyticsReader> SHARED = new ConcurrentHashMap<>();
    private static final Set<String> KNOWN_DATASETS = Set.of(
        "kline_daily", "kline_index", "factor_daily", "kline_weekly", "kline_monthly",
        "fin_data_versions", "corporate_events", "stock_master", "stock_enrichment",
        "stock_industry_history", "universe_history", "trading_calendar",
        "factor_panel", "score_cache", "custom_factor_panel", "minute_bars",
        "macro_series", "research_reports");
    private static final AnalyticsMetrics METRICS = new AnalyticsMetrics();

    private static final class DatasetMetrics {
        final LongAdder ok = new LongAdder();
        final LongAdder failed = new LongAdder();
        final LongAdder totalNanos = new LongAdder();
        final AtomicLong maxNanos = new AtomicLong();
        volatile String lastError;
    }

    private static final class AnalyticsMetrics {
        final LongAdder readsOk = new LongAdder();
        final LongAdder readsFailed = new LongAdder();
        final LongAdder readNanos = new LongAdder();
        final AtomicLong readMaxNanos = new AtomicLong();
        final LongAdder fallbackTotal = new LongAdder();
        final ConcurrentMap<String, DatasetMetrics> datasets = new ConcurrentHashMap<>();
        final ConcurrentMap<String, LongAdder> fallbackByReason = new ConcurrentHashMap<>();
        final ConcurrentMap<String, LongAdder> fallbackByDataset = new ConcurrentHashMap<>();

        void recordRead(String dataset, long nanos, boolean ok, Throwable error) {
            String ds = dataset == null || dataset.isBlank() ? "unknown" : dataset;
            var stat = datasets.computeIfAbsent(ds, k -> new DatasetMetrics());
            readNanos.add(nanos);
            bumpMax(readMaxNanos, nanos);
            if (ok) {
                readsOk.increment();
                stat.ok.increment();
            } else {
                readsFailed.increment();
                stat.failed.increment();
                stat.lastError = error == null ? "unknown"
                    : (error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage());
            }
            stat.totalNanos.add(nanos);
            bumpMax(stat.maxNanos, nanos);
        }

        void recordFallback(String dataset, String reason) {
            String ds = dataset == null || dataset.isBlank() ? "unknown" : dataset;
            String rs = reason == null || reason.isBlank() ? "unknown" : reason;
            fallbackTotal.increment();
            fallbackByDataset.computeIfAbsent(ds, k -> new LongAdder()).increment();
            fallbackByReason.computeIfAbsent(rs, k -> new LongAdder()).increment();
        }

        void reset() {
            readsOk.reset();
            readsFailed.reset();
            readNanos.reset();
            readMaxNanos.set(0);
            fallbackTotal.reset();
            datasets.clear();
            fallbackByReason.clear();
            fallbackByDataset.clear();
        }

        Map<String, Object> readsSnapshot() {
            long ok = readsOk.sum(), failed = readsFailed.sum();
            long nanos = readNanos.sum();
            long count = ok + failed;
            var out = new LinkedHashMap<String, Object>();
            out.put("ok", ok);
            out.put("failed", failed);
            out.put("totalMs", nanos / 1_000_000.0);
            out.put("avgMs", count > 0 ? (nanos / 1_000_000.0) / count : 0.0);
            out.put("maxMs", readMaxNanos.get() / 1_000_000.0);
            var byDs = new LinkedHashMap<String, Object>();
            for (String ds : new java.util.TreeSet<>(datasets.keySet())) {
                var st = datasets.get(ds);
                long n = st.ok.sum() + st.failed.sum();
                var item = new LinkedHashMap<String, Object>();
                item.put("ok", st.ok.sum());
                item.put("failed", st.failed.sum());
                item.put("totalMs", st.totalNanos.sum() / 1_000_000.0);
                item.put("avgMs", n > 0 ? (st.totalNanos.sum() / 1_000_000.0) / n : 0.0);
                item.put("maxMs", st.maxNanos.get() / 1_000_000.0);
                if (st.lastError != null) item.put("lastError", st.lastError);
                byDs.put(ds, item);
            }
            out.put("byDataset", byDs);
            return out;
        }

        Map<String, Object> fallbacksSnapshot() {
            var out = new LinkedHashMap<String, Object>();
            out.put("total", fallbackTotal.sum());
            var byReason = new LinkedHashMap<String, Object>();
            for (String key : new java.util.TreeSet<>(fallbackByReason.keySet())) {
                byReason.put(key, fallbackByReason.get(key).sum());
            }
            out.put("byReason", byReason);
            var byDs = new LinkedHashMap<String, Object>();
            for (String key : new java.util.TreeSet<>(fallbackByDataset.keySet())) {
                byDs.put(key, fallbackByDataset.get(key).sum());
            }
            out.put("byDataset", byDs);
            return out;
        }
    }

    private static void bumpMax(AtomicLong holder, long value) {
        long cur;
        do {
            cur = holder.get();
            if (value <= cur) return;
        } while (!holder.compareAndSet(cur, value));
    }

    /** Single root-resolution point shared by reader and export/warmup services. */
    public static Path configuredRoot() {
        // Same precedence as scripts/harness_layout.analytics_dir(): explicit system
        // property, then the two documented env overrides, then the data-layout default.
        String override = System.getProperty(DIR_PROP);
        if (override == null || override.isBlank()) override = System.getenv("HARNESS_ANALYTICS_DIR");
        if (override == null || override.isBlank()) override = System.getenv("ANALYTICS_DUCKDB_DIR");
        return override != null && !override.isBlank()
            ? Path.of(override).toAbsolutePath().normalize() : DataLayout.analyticsDir();
    }

    private static final Pattern PANEL_NAME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}\\.jsonl\\.gz$");
    private static final Pattern PANEL_DATE = Pattern.compile("(\\d{4}-\\d{2}-\\d{2})\\.jsonl\\.gz$");
    private static final Pattern SCORE_NAME =
        Pattern.compile(".+_v\\d+_.+_\\d{4}-\\d{2}-\\d{2}\\.jsonl$");
    private static final Pattern SCORE_DATE = Pattern.compile("_(\\d{4}-\\d{2}-\\d{2})\\.jsonl$");
    private static final Pattern CUSTOM_PANEL_NAME = Pattern.compile("\\d{4}-\\d{2}-\\d{2}\\.json$");
    private static final Pattern CUSTOM_PANEL_DATE =
        Pattern.compile("(\\d{4}-\\d{2}-\\d{2})\\.json$");
    private static final Pattern KEY_DIR_NAME = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern MINUTE_NAME =
        Pattern.compile("\\d{4}-\\d{2}-\\d{2}\\.jsonl\\.gz$");
    private static final Pattern MINUTE_DATE =
        Pattern.compile("(\\d{4}-\\d{2}-\\d{2})\\.jsonl\\.gz$");
    private static final Pattern MINUTE_PERIOD_DIR = Pattern.compile("m1|m5|m15|m30|m60");

    private static boolean isOutputDataset(String dataset) {
        return "factor_panel".equals(dataset) || "score_cache".equals(dataset)
            || "custom_factor_panel".equals(dataset) || "minute_bars".equals(dataset);
    }

    private record OutputFile(String rel, long size, long mtimeNanos, String date) {}
    private static boolean validDateString(String date) {
        if (date == null) return false;
        try { LocalDate.parse(date); return true; }
        catch (Exception e) { return false; }
    }


    private Fp currentOutputFingerprint(String dataset) {
        Path outputs = DataLayout.outputsDir();
        Path base;
        boolean factorPanel = "factor_panel".equals(dataset);
        boolean customPanel = "custom_factor_panel".equals(dataset);
        boolean minuteBars = "minute_bars".equals(dataset);
        if (factorPanel) {
            base = outputs.resolve("factor-panel");
        } else if ("score_cache".equals(dataset)) {
            base = outputs.resolve("score-cache");
        } else if (customPanel) {
            base = DataLayout.factorsDir().resolve("values").resolve("panels");
        } else if (minuteBars) {
            base = DataLayout.homeDir().resolve("store/minute");
        } else {
            return null;
        }
        if (!Files.isDirectory(base)) return null; // 源目录缺失 → 无法校验（保持可用）
        var files = new ArrayList<OutputFile>();
        try {
            if (minuteBars) {
                try (var walk = Files.walk(base, 4)) {
                    for (Path p : walk.filter(Files::isRegularFile).toList()) {
                        String name = p.getFileName().toString();
                        if (!MINUTE_NAME.matcher(name).matches()) continue;
                        Path rel = base.relativize(p);
                        if (rel.getNameCount() != 3) continue;
                        if (!MINUTE_PERIOD_DIR.matcher(rel.getName(0).toString()).matches()) continue;
                        Matcher dm = MINUTE_DATE.matcher(name);
                        String date = dm.find() ? dm.group(1) : null;
                        files.add(new OutputFile(rel.toString().replace('\\', '/'),
                            Files.size(p), Files.getLastModifiedTime(p).to(TimeUnit.NANOSECONDS),
                            date));
                    }
                }
            } else if (customPanel) {
                try (var walk = Files.walk(base, 3)) {
                    for (Path p : walk.filter(Files::isRegularFile).toList()) {
                        String name = p.getFileName().toString();
                        if (!CUSTOM_PANEL_NAME.matcher(name).matches()) continue;
                        Path rel = base.relativize(p);
                        if (rel.getNameCount() != 2) continue;
                        if (!KEY_DIR_NAME.matcher(rel.getName(0).toString()).matches()) continue;
                        Matcher dm = CUSTOM_PANEL_DATE.matcher(name);
                        String date = dm.find() ? dm.group(1) : null;
                        if (!validDateString(date)) continue;
                        files.add(new OutputFile(rel.toString().replace('\\', '/'),
                            Files.size(p), Files.getLastModifiedTime(p).to(TimeUnit.NANOSECONDS),
                            date));
                    }
                }
            } else if (factorPanel) {
                try (var walk = Files.walk(base, 5)) {
                    for (Path p : walk.filter(Files::isRegularFile).toList()) {
                        String name = p.getFileName().toString();
                        if (!PANEL_NAME.matcher(name).matches()) continue;
                        Path rel = base.relativize(p);
                        if (rel.getNameCount() != 4) continue;
                        Matcher dm = PANEL_DATE.matcher(name);
                        String date = dm.find() ? dm.group(1) : null;
                        files.add(new OutputFile(rel.toString().replace('\\', '/'),
                            Files.size(p), Files.getLastModifiedTime(p).to(TimeUnit.NANOSECONDS),
                            date));
                    }
                }
            } else {
                try (var list = Files.list(base)) {
                    for (Path p : list.filter(Files::isRegularFile).toList()) {
                        String name = p.getFileName().toString();
                        if (!SCORE_NAME.matcher(name).matches()) continue;
                        Matcher dm = SCORE_DATE.matcher(name);
                        String date = dm.find() ? dm.group(1) : null;
                        files.add(new OutputFile(name, Files.size(p),
                            Files.getLastModifiedTime(p).to(TimeUnit.NANOSECONDS), date));
                    }
                }
            }
        } catch (Exception e) {
            LOG.debug("analytics 输出指纹计算失败 ({}): {}", dataset, e.getMessage());
            return null;
        }
        files.sort(java.util.Comparator.comparing(OutputFile::rel));
        String latest = null;
        var lines = new ArrayList<String>(files.size());
        for (var f : files) {
            lines.add(f.rel() + "|" + f.size() + "|" + f.mtimeNanos());
            if (f.date() != null && (latest == null || f.date().compareTo(latest) > 0)) {
                latest = f.date();
            }
        }
        String digest = sha256Hex(String.join("\n", lines));
        return new Fp(String.valueOf(files.size()), latest, digest);
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(text.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private record AvailState(String stamp, boolean ok, boolean freshnessFresh,
                              String reason, long checkedAtNanos) {}
    private record Validated(String error, JsonObject datasetManifest) {}

    private final Path root;
    private volatile JsonObject manifest;
    private volatile String manifestStamp;
    private volatile boolean manifestValid;
    private final Database sourceDb;
    private final boolean autoMode;
    private final Map<String, AvailState> available = new ConcurrentHashMap<>();
    /** 有界惰性连接池：默认 4 条独立 DuckDB 连接并发读 Parquet，避免并行评分/回测被单连接串行化。 */
    private final int maxConnections;
    private final Semaphore connectionSlots;
    private final ConcurrentLinkedQueue<Connection> idleConnections = new ConcurrentLinkedQueue<>();
    private volatile boolean closed;

    private DuckDbAnalyticsReader(Path root, JsonObject manifest, String manifestStamp,
                                  Database sourceDb, boolean autoMode) {
        this.root = root;
        this.manifest = manifest;
        this.manifestStamp = manifestStamp;
        this.manifestValid = manifest != null;
        this.sourceDb = sourceDb;
        this.autoMode = autoMode;
        int n = 4;
        String np = System.getProperty("analytics.duckdb.connections");
        if (np != null && !np.isBlank()) {
            try { n = Math.max(1, Math.min(8, Integer.parseInt(np.strip()))); }
            catch (NumberFormatException ignored) { }
        }
        this.maxConnections = n;
        this.connectionSlots = new Semaphore(n, true);
    }

    /** 按环境配置返回 reader（不校验源库，仅供校验/独立测试；Store 使用带 Database 的重载）。 */
    public static DuckDbAnalyticsReader fromEnvironment() {
        return fromEnvironment(null);
    }

    /**
     * 按环境配置返回共享 reader；{@code enabled=false} 或缺少 duckdb_jdbc 返回 null。
     * 分析层目录/manifest 允许稍后由导出任务创建（auto 模式下动态 reload）。
     */
    public static DuckDbAnalyticsReader fromEnvironment(Database db) {
        String flag = System.getProperty(ENABLED_PROP, "auto").trim().toLowerCase();
        if (flag.equals("false") || flag.equals("0") || flag.equals("off") || flag.equals("no")) {
            return null;
        }
        Path root = configuredRoot();
        boolean explicit = flag.equals("true") || flag.equals("1") || flag.equals("on")
            || flag.equals("yes");
        try {
            Class.forName("org.duckdb.DuckDBDriver");
        } catch (Throwable t) {
            LOG.warn("analytics.duckdb 已启用但缺少 duckdb_jdbc: {}", t.toString());
            return null;
        }
        Path norm = root.toAbsolutePath().normalize();
        String key = norm + "|" + (db == null ? "none" : Integer.toHexString(System.identityHashCode(db)))
            + "|" + (explicit ? "forced" : "auto");
        return SHARED.computeIfAbsent(key, k -> {
            Path mf = norm.resolve("manifest.json");
            JsonObject obj = null;
            if (Files.isRegularFile(mf)) {
                try {
                    obj = parseManifest(mf);
                } catch (Exception e) {
                    LOG.warn("analytics manifest 无效，回退 SQLite: {}", e.getMessage());
                }
            } else if (explicit) {
                LOG.warn("analytics.duckdb=true 但分析层 manifest 不存在: {}", mf);
            }
            return new DuckDbAnalyticsReader(norm, obj, fileStamp(mf), db, !explicit);
        });
    }

    private static JsonObject parseManifest(Path mf) throws Exception {
        var obj = JsonUtils.parseObject(Files.readString(mf));
        if (obj == null) throw new IllegalArgumentException("manifest.json 解析为空");
        if (!FORMAT.equals(obj.getString("format"))) {
            throw new IllegalArgumentException("manifest format 不匹配: " + obj.getString("format"));
        }
        Long layer = obj.getLong("layerVersion");
        if (layer == null || layer != LAYER_VERSION) {
            throw new IllegalArgumentException("manifest layerVersion 不匹配: " + layer);
        }
        if (obj.getObject("datasets") == null) {
            throw new IllegalArgumentException("manifest 缺少 datasets");
        }
        return obj;
    }

    private static String fileStamp(Path p) {
        try {
            if (!Files.isRegularFile(p)) return "missing";
            return Files.size(p) + "|" + Files.getLastModifiedTime(p).toInstant();
        } catch (Exception e) {
            return "error";
        }
    }

    /** 当前进程是否已完成一次 manifest 加载 / 校验通过。 */
    public synchronized boolean manifestReady() {
        return reloadManifestIfChanged();
    }

    private synchronized boolean reloadManifestIfChanged() {
        Path mf = root.resolve("manifest.json");
        String stamp = fileStamp(mf);
        if (stamp.equals(manifestStamp)) return manifestValid;
        manifestStamp = stamp;
        available.clear();
        if (!Files.isRegularFile(mf)) {
            manifest = null;
            manifestValid = false;
            return false;
        }
        try {
            manifest = parseManifest(mf);
            manifestValid = true;
        } catch (Exception e) {
            manifest = null;
            manifestValid = false;
            LOG.warn("analytics manifest 无效，回退 SQLite: {}", e.getMessage());
        }
        return manifestValid;
    }

    /** 共享 reader 生命周期收尾：关闭所有 DuckDB JDBC 连接并清空共享缓存/哈希缓存。 */
    public static void shutdownAll() {
        for (var r : SHARED.values()) {
            try { r.close(); } catch (Exception ignored) { }
        }
        SHARED.clear();
        HASH_CACHE.clear();
    }

    /** 测试/重新加载用：等价于 shutdownAll（下次读取重新解析 manifest），并清空进程指标。 */
    public static void resetSharedCache() {
        shutdownAll();
        METRICS.reset();
    }

    /** 进程内分析层读取/回退/连接池指标（/api/metrics、/api/data/stats 用）。 */
    public static Map<String, Object> metricsSnapshot() {
        var out = new LinkedHashMap<String, Object>();
        out.put("enabled", System.getProperty(ENABLED_PROP, "auto"));
        out.put("analyticsDir", configuredRoot().toString());
        out.put("reads", METRICS.readsSnapshot());
        out.put("fallbacks", METRICS.fallbacksSnapshot());
        long readers = 0, active = 0, idle = 0, max = 0;
        for (var r : SHARED.values()) {
            readers++;
            active += r.activeConnections();
            idle += r.idleConnections.size();
            max += r.maxConnections;
        }
        var pool = new LinkedHashMap<String, Object>();
        pool.put("readers", readers);
        pool.put("maxConnections", max);
        pool.put("active", active);
        pool.put("idle", idle);
        out.put("pool", pool);
        return out;
    }

    /** manifest 紧凑摘要（不触发完整 sha256 校验；大校验仍在读取数据集时做）。 */
    public static Map<String, Object> manifestSummary() {
        Path mf = configuredRoot().resolve("manifest.json");
        var out = new LinkedHashMap<String, Object>();
        out.put("path", mf.toString());
        if (!Files.isRegularFile(mf)) {
            out.put("exists", false);
            return out;
        }
        out.put("exists", true);
        try {
            var m = parseManifest(mf);
            out.put("valid", true);
            out.put("format", m.getString("format"));
            out.put("layerVersion", m.getLong("layerVersion"));
            out.put("generatorVersion", m.getString("generatorVersion"));
            out.put("generatedAt", m.getString("generatedAt"));
            var datasets = new LinkedHashMap<String, Object>();
            var dsObj = m.getObject("datasets");
            if (dsObj != null) {
                out.put("datasetCount", dsObj.keySet().size());
                for (String name : dsObj.keySet()) {
                    var e = dsObj.getObject(name);
                    if (e == null) continue;
                    var item = new LinkedHashMap<String, Object>();
                    item.put("status", e.getString("status"));
                    item.put("rowCount", e.getLong("rowCount"));
                    item.put("partitionCount", e.getLong("partitionCount"));
                    item.put("watermark", e.getString("watermark"));
                    datasets.put(name, item);
                }
            } else {
                out.put("datasetCount", 0);
            }
            out.put("datasets", datasets);
        } catch (Exception e) {
            out.put("valid", false);
            out.put("error", e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
        return out;
    }

    /** /api/data/stats、/api/metrics 共用的分析层观测快照（指标 + manifest 摘要）。 */
    public static Map<String, Object> statusSnapshot() {
        var out = new LinkedHashMap<String, Object>(metricsSnapshot());
        out.put("manifest", manifestSummary());
        return out;
    }

    private int activeConnections() {
        return Math.max(0, maxConnections - connectionSlots.availablePermits());
    }

    public synchronized void close() {
        closed = true;
        Connection c;
        while ((c = idleConnections.poll()) != null) {
            try { c.close(); } catch (Exception e) {
                LOG.debug("DuckDB analytics connection close failed: {}", e.getMessage());
            }
        }
        available.clear();
    }

    public Path root() { return root; }

    /** 某数据集是否有通过 manifest 校验的完整 Parquet 分区（否则调用方回退 SQLite）。 */
    public synchronized boolean hasDataset(String dataset) {
        if (!reloadManifestIfChanged()) {
            METRICS.recordFallback(dataset, "manifestUnavailable");
            return false;
        }
        String stamp = datasetManifestStamp(dataset);
        var cached = available.get(dataset);
        long now = System.nanoTime();
        long ttl = freshnessTtlNanos();
        if (cached != null && cached.stamp().equals(stamp)) {
            if (!cached.ok()) {
                METRICS.recordFallback(dataset, "datasetInvalid");
                return false;
            }
            if ((sourceDb == null && !isOutputDataset(dataset)) || !autoMode) return true;
            if (now - cached.checkedAtNanos() < ttl) {
                if (!cached.freshnessFresh()) METRICS.recordFallback(dataset, "stale");
                return cached.freshnessFresh();
            }
            // TTL 到期后重算新鲜度（fresh/stale 都受 TTL 保护，避免每条查询都打 SQLite）
            var dm = loadDatasetManifest(dataset);
            String err = freshnessError(dataset, dm);
            boolean fresh = err == null;
            if (!fresh && cached.freshnessFresh()) {
                LOG.warn("analytics 数据集 '{}' 已过期，auto 模式回退 SQLite: {}", dataset, err);
            }
            available.put(dataset, new AvailState(stamp, true, fresh, err, now));
            if (!fresh) METRICS.recordFallback(dataset, "stale");
            return fresh;
        }
        try {
            Validated v = validateDataset(dataset);
            if (v.error() != null) {
                LOG.warn("analytics 数据集 '{}' 校验失败，回退 SQLite: {}", dataset, v.error());
                available.put(dataset, new AvailState(stamp, false, false, v.error(), now));
                METRICS.recordFallback(dataset, "datasetInvalid");
                return false;
            }
            if (!hasParquet(dirOf(dataset))) {
                String err = "manifest 通过但目录无 Parquet";
                LOG.warn("analytics 数据集 '{}' {}，回退 SQLite", dataset, err);
                available.put(dataset, new AvailState(stamp, false, false, err, now));
                METRICS.recordFallback(dataset, "datasetUnavailable");
                return false;
            }
            boolean fresh = true;
            String freshErr = null;
            if (sourceDb != null || isOutputDataset(dataset)) {
                freshErr = freshnessError(dataset, v.datasetManifest());
                if (freshErr != null) {
                    if (autoMode) {
                        fresh = false;
                        LOG.warn("analytics 数据集 '{}' 已过期，auto 模式回退 SQLite: {}",
                            dataset, freshErr);
                    } else {
                        LOG.warn("analytics 数据集 '{}' 已过期（analytics.duckdb.enabled=true 强制使用）: {}",
                            dataset, freshErr);
                    }
                }
            }
            available.put(dataset, new AvailState(stamp, true, fresh, freshErr, now));
            if (!fresh) METRICS.recordFallback(dataset, "stale");
            return fresh;
        } catch (Exception e) {
            LOG.warn("analytics 数据集 '{}' 校验异常，回退 SQLite: {}", dataset, e.toString());
            available.put(dataset, new AvailState(stamp, false, false, e.toString(), now));
            METRICS.recordFallback(dataset, "datasetInvalid");
            return false;
        }
    }

    private static long freshnessTtlNanos() {
        String raw = System.getProperty("analytics.duckdb.freshnessTtlSeconds");
        long sec = 30;
        if (raw != null && !raw.isBlank()) {
            try { sec = Math.max(0, Long.parseLong(raw.strip())); }
            catch (NumberFormatException ignored) { }
        }
        return java.util.concurrent.TimeUnit.SECONDS.toNanos(sec);
    }

    private String datasetManifestStamp(String dataset) {
        String rel = "_manifest/" + dataset + ".json";
        Path mp = safeResolve(rel);
        return dataset + "|" + fileStamp(mp);
    }

    private JsonObject loadDatasetManifest(String dataset) {
        try {
            var datasets = manifest != null ? manifest.getObject("datasets") : null;
            var entry = datasets != null ? datasets.getObject(dataset) : null;
            String rel = entry != null ? entry.getString("manifest") : null;
            if (rel == null || rel.isBlank()) rel = "_manifest/" + dataset + ".json";
            Path mp = safeResolve(rel);
            if (mp == null || !Files.isRegularFile(mp)) return null;
            return JsonUtils.parseObject(Files.readString(mp));
        } catch (Exception e) {
            return null;
        }
    }

    private Path dirOf(String dataset) { return root.resolve(dataset); }

    private static boolean hasParquet(Path dir) {
        if (!Files.isDirectory(dir)) return false;
        try (var s = Files.walk(dir, 8)) {
            return s.anyMatch(p -> p.getFileName().toString().endsWith(".parquet"));
        } catch (Exception e) {
            return false;
        }
    }

    private Path safeResolve(String rel) {
        try {
            Path base = root.toAbsolutePath().normalize();
            Path p = base.resolve(rel).normalize();
            return p.startsWith(base) ? p : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static String sha256Hex(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (var in = Files.newInputStream(file)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        var digest = md.digest();
        var sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    /** 结构校验（manifest 字段/分区文件/大小/sha256/行数）；返回 Validated(error,datasetManifest)。 */
    private Validated validateDataset(String dataset) throws Exception {
        var datasets = manifest != null ? manifest.getObject("datasets") : null;
        var entry = datasets != null ? datasets.getObject(dataset) : null;
        if (entry == null) return new Validated("全局 manifest 未登记该数据集", null);
        if (!"complete".equals(entry.getString("status"))) {
            return new Validated("全局 manifest status=" + entry.getString("status"), null);
        }
        String rel = entry.getString("manifest");
        if (rel == null || rel.isBlank()) return new Validated("全局 manifest 缺少 dataset manifest 路径", null);
        Path mp = safeResolve(rel);
        if (mp == null || !Files.isRegularFile(mp)) return new Validated("dataset manifest 不存在: " + rel, null);
        JsonObject dm = JsonUtils.parseObject(Files.readString(mp));
        if (dm == null) return new Validated("dataset manifest 解析失败: " + rel, null);
        if (!dataset.equals(dm.getString("dataset"))) {
            return new Validated("dataset manifest dataset 名不匹配: " + dm.getString("dataset"), dm);
        }
        if (!"complete".equals(dm.getString("status"))) {
            return new Validated("dataset status=" + dm.getString("status"), dm);
        }
        Long sv = dm.getLong("schemaVersion");
        if (sv == null || sv != LAYER_VERSION) return new Validated("schemaVersion=" + sv, dm);
        if (!"parquet".equals(dm.getString("format"))) {
            return new Validated("format=" + dm.getString("format"), dm);
        }
        JsonArray parts = dm.getArray("partitions");
        if (parts == null) return new Validated("缺少 partitions", dm);
        Long pc = dm.getLong("partitionCount");
        if (pc == null || pc != parts.size()) return new Validated("partitionCount 不一致", dm);
        Long rc = dm.getLong("rowCount");
        long sumRows = 0;
        for (int i = 0; i < parts.size(); i++) {
            JsonObject p = parts.getObject(i);
            if (p == null) return new Validated("partition[" + i + "] 非法", dm);
            String path = p.getString("path");
            Long rows = p.getLong("rows");
            Long bytes = p.getLong("bytes");
            String sha = p.getString("sha256");
            if (path == null || path.isBlank() || rows == null || rows < 0
                    || bytes == null || bytes < 0 || sha == null || sha.isBlank()) {
                return new Validated("partition[" + i + "] 字段缺失", dm);
            }
            Path fp = safeResolve(path);
            if (fp == null || !Files.isRegularFile(fp)) {
                return new Validated("分区文件不存在/路径非法: " + path, dm);
            }
            long actualSize = Files.size(fp);
            if (actualSize != bytes) {
                return new Validated("分区大小不匹配: " + path + " (manifest=" + bytes
                    + ", actual=" + actualSize + ")", dm);
            }
            String mtime = Files.getLastModifiedTime(fp).toInstant().toString();
            String cacheKey = fp.toAbsolutePath() + "|" + actualSize + "|" + mtime + "|" + sha.toLowerCase();
            Boolean ok = HASH_CACHE.get(cacheKey);
            if (ok == null) {
                ok = sha.equalsIgnoreCase(sha256Hex(fp));
                if (ok) HASH_CACHE.put(cacheKey, Boolean.TRUE);
            }
            if (!ok) return new Validated("分区 sha256 不匹配: " + path, dm);
            sumRows += rows;
        }
        if (rc == null || rc != sumRows) {
            return new Validated("rowCount 不一致 (manifest=" + rc + ", sum=" + sumRows + ")", dm);
        }
        Long entryRows = entry.getLong("rowCount");
        if (entryRows != null && entryRows != sumRows) {
            return new Validated("全局 manifest rowCount 不一致", dm);
        }
        Long entryParts = entry.getLong("partitionCount");
        if (entryParts != null && entryParts != parts.size()) {
            return new Validated("全局 manifest partitionCount 不一致", dm);
        }
        return new Validated(null, dm);
    }

    private record Fp(String rows, String watermark, String extra) {}

    private boolean tableExists(String table) {
        try {
            return sourceDb.query("SELECT name FROM sqlite_master WHERE type='table' AND name = ?",
                table).one(Row.class).isPresent();
        } catch (Exception e) {
            return false;
        }
    }

    private Fp queryFp(String sql, Object... args) {
        try {
            var row = sourceDb.query(sql, args).one(Row.class);
            if (row.isEmpty()) return null;
            return new Fp(row.get().asString("r"), row.get().asString("w"),
                row.get().asString("e"));
        } catch (Exception e) {
            return null;
        }
    }

    /** 当前源数据指纹：基础聚合 + 源表修订号（触发器维护，能发现聚合看不出的 in-place 写入）。 */
    private Fp currentSourceFingerprint(String dataset) {
        Fp fp = baseSourceFingerprint(dataset);
        if (fp == null || isOutputDataset(dataset)) return fp;
        String rev = AnalyticsSourceRevision.revision(sourceDb, dataset);
        if (rev == null) return fp;   // 旧库/测试未安装 revision 表：保持旧指纹
        return new Fp(fp.rows(), fp.watermark(),
            AnalyticsSourceRevision.appendToExtra(fp.extra(), rev));
    }

    /** 当前源数据基础指纹（表数据走 market.db SQL；输出型数据集走 outputs 文件清单）。 */
    private Fp baseSourceFingerprint(String dataset) {
        if (isOutputDataset(dataset)) {
            return currentOutputFingerprint(dataset);
        }
        if (sourceDb == null) return null;
        if (dataset.equals("kline_daily") || dataset.equals("kline_weekly")
                || dataset.equals("kline_monthly") || dataset.equals("trading_calendar")) {
            if (tableExists("data_coverage")) {
                var row = queryFp("SELECT CAST(SUM(bars) AS TEXT) AS r,"
                    + " CAST(MAX(last_date) AS TEXT) AS w,"
                    + " CAST(MAX(updated_at) AS TEXT) AS e"
                    + " FROM data_coverage WHERE period='DAILY'");
                if (row != null && row.rows() != null && !row.rows().equals("0")) return row;
            }
            if (!tableExists("kline_daily")) return null;
            return queryFp("SELECT CAST(COUNT(*) AS TEXT) AS r,"
                + " CAST(MAX(trade_date) AS TEXT) AS w, NULL AS e FROM kline_daily");
        }
        if (dataset.equals("kline_index")) {
            if (!tableExists("kline_index")) return null;
            return queryFp("SELECT CAST(COUNT(*) AS TEXT) AS r,"
                + " CAST(MAX(trade_date) AS TEXT) AS w, NULL AS e FROM kline_index");
        }
        if (dataset.equals("factor_daily")) {
            if (tableExists("factor_coverage")) {
                var row = queryFp("SELECT CAST(COUNT(*) AS TEXT) AS r,"
                    + " CAST(MAX(last_date) AS TEXT) AS w,"
                    + " CAST(COALESCE(SUM(factor_version), 0) AS TEXT) AS e"
                    + " FROM factor_coverage");
                if (row != null && row.rows() != null && !row.rows().equals("0")) return row;
            }
            if (!tableExists("factor_daily")) return null;
            return queryFp("SELECT CAST(COUNT(*) AS TEXT) AS r,"
                + " CAST(MAX(trade_date) AS TEXT) AS w, NULL AS e FROM factor_daily");
        }
        if (dataset.equals("fin_data_versions")) {
            if (!tableExists("fin_data_versions")) return null;
            return queryFp("SELECT CAST(COUNT(*) AS TEXT) AS r,"
                + " CAST(MAX(COALESCE(observed_date, visible_date, report_date)) AS TEXT) AS w,"
                + " CAST(MAX(visible_date) AS TEXT) AS e FROM fin_data_versions");
        }
        if (dataset.equals("corporate_events")) {
            if (!tableExists("corporate_events")) return null;
            return queryFp("SELECT CAST(COUNT(*) AS TEXT) AS r,"
                + " CAST(MAX(ex_date) AS TEXT) AS w,"
                + " CAST(MAX(created_at) AS TEXT) AS e FROM corporate_events");
        }
        if (dataset.equals("stock_master")) {
            if (!tableExists("stock_master")) return null;
            return queryFp("SELECT CAST(COUNT(*) AS TEXT) AS r,"
                + " CAST(MAX(updated_at) AS TEXT) AS w, NULL AS e FROM stock_master");
        }
        if (dataset.equals("stock_enrichment")) {
            if (!tableExists("stock_enrichment")) return null;
            return queryFp("SELECT CAST(COUNT(*) AS TEXT) AS r,"
                + " CAST(MAX(updated_at) AS TEXT) AS w,"
                + " CAST(MAX(enriched_at) AS TEXT) AS e FROM stock_enrichment");
        }
        if (dataset.equals("stock_industry_history")) {
            if (!tableExists("stock_industry_history")) return null;
            return queryFp("SELECT CAST(COUNT(*) AS TEXT) AS r,"
                + " CAST(MAX(effective_date) AS TEXT) AS w,"
                + " CAST(MAX(created_at) AS TEXT) AS e FROM stock_industry_history");
        }
        if (dataset.equals("universe_history")) {
            if (!tableExists("universe_history")) return null;
            return queryFp("SELECT CAST(COUNT(*) AS TEXT) AS r,"
                + " CAST(MAX(trade_date) AS TEXT) AS w, NULL AS e FROM universe_history");
        }
        if (dataset.equals("macro_series")) {
            if (!tableExists("macro_series")) return null;
            return queryFp("SELECT CAST(COUNT(*) AS TEXT) AS r,"
                + " CAST(MAX(as_of) AS TEXT) AS w, NULL AS e FROM macro_series");
        }
        if (dataset.equals("research_reports")) {
            if (!tableExists("research_reports")) return null;
            return queryFp("SELECT CAST(COUNT(*) AS TEXT) AS r,"
                + " CAST(MAX(fetched_at) AS TEXT) AS w,"
                + " CAST(MAX(publish_date) AS TEXT) AS e FROM research_reports");
        }
        return null;
    }

    /**
     * 运维诊断：逐数据集报告源指纹新鲜度（不做文件哈希/内容校验，不触发回退）。
     * 返回 dataset -> {state: fresh|stale|unknown, reason?, expected?, current?}。
     */
    public synchronized Map<String, Object> freshnessReport() {
        var out = new LinkedHashMap<String, Object>();
        if (!reloadManifestIfChanged()) return out;
        var datasets = manifest.getObject("datasets");
        if (datasets == null) return out;
        for (String ds : datasets.keySet()) {
            var item = new LinkedHashMap<String, Object>();
            try {
                var entry = datasets.getObject(ds);
                String rel = entry != null ? entry.getString("manifest") : null;
                Path mp = rel != null ? safeResolve(rel) : null;
                JsonObject dm = mp != null && Files.isRegularFile(mp)
                    ? JsonUtils.parseObject(Files.readString(mp)) : null;
                var expected = dm != null ? dm.getObject("sourceFingerprint") : null;
                if (expected == null) {
                    item.put("state", "unknown");
                    item.put("reason", "manifest 未记录 sourceFingerprint");
                } else if (sourceDb == null && !isOutputDataset(ds)) {
                    item.put("state", "unknown");
                    item.put("reason", "未绑定源数据库");
                } else {
                    var current = currentSourceFingerprint(ds);
                    if (current == null) {
                        item.put("state", "unknown");
                        item.put("reason", "源表缺失/无法计算指纹");
                    } else {
                        String er = expected.getString("rows");
                        String ew = expected.getString("watermark");
                        String ee = expected.getString("extra");
                        boolean same = java.util.Objects.equals(er, current.rows())
                            && java.util.Objects.equals(ew, current.watermark())
                            && java.util.Objects.equals(ee, current.extra());
                        item.put("state", same ? "fresh" : "stale");
                        if (!same) item.put("reason", "源数据已变化");
                        item.put("expected", Map.of(
                            "rows", er == null ? "" : er,
                            "watermark", ew == null ? "" : ew,
                            "extra", ee == null ? "" : ee));
                        item.put("current", Map.of(
                            "rows", current.rows() == null ? "" : current.rows(),
                            "watermark", current.watermark() == null ? "" : current.watermark(),
                            "extra", current.extra() == null ? "" : current.extra()));
                    }
                }
            } catch (Exception e) {
                item.put("state", "unknown");
                item.put("reason", e.toString());
            }
            out.put(ds, item);
        }
        return out;
    }

    private String freshnessError(String dataset, JsonObject datasetManifest) {
        var expected = datasetManifest.getObject("sourceFingerprint");
        if (expected == null) return null;
        if (!isOutputDataset(dataset) && sourceDb == null) return null;
        var current = currentSourceFingerprint(dataset);
        if (current == null) return null; // 源表缺失/无法校验 → 保持可用
        String er = expected.getString("rows");
        String ew = expected.getString("watermark");
        String ee = expected.getString("extra");
        if (java.util.Objects.equals(er, current.rows())
                && java.util.Objects.equals(ew, current.watermark())
                && java.util.Objects.equals(ee, current.extra())) {
            return null;
        }
        return "源数据已变化（manifest rows=" + er + ", watermark=" + ew + ", extra=" + ee
            + "; current rows=" + current.rows() + ", watermark=" + current.watermark()
            + ", extra=" + current.extra() + "）";
    }

    private Integer watermarkYear(String dataset) {
        try {
            var datasets = manifest != null ? manifest.getObject("datasets") : null;
            var entry = datasets != null ? datasets.getObject(dataset) : null;
            String w = entry != null ? entry.getString("watermark") : null;
            if (w == null || w.length() < 4) return null;
            return Integer.parseInt(w.substring(0, 4));
        } catch (Exception e) {
            return null;
        }
    }

    /** 按最新水位年裁剪 hive year 分区（span 年）；水位未知返回空串（不裁剪）。 */
    private String latestYearFilter(String dataset, int span) {
        Integer y = watermarkYear(dataset);
        if (y == null) return "";
        return " AND year BETWEEN " + (y - Math.max(1, span) + 1) + " AND " + y;
    }

    private List<LocalDate> distinctTradeDates(String g, String market, int limit, String yearClause)
            throws Exception {
        var out = new ArrayList<LocalDate>();
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection,
                 "SELECT DISTINCT trade_date FROM read_parquet(?, hive_partitioning=true) "
                     + "WHERE market = ?" + yearClause + " ORDER BY trade_date DESC LIMIT ?",
                 g, market, Math.max(1, limit));
             var rs = ps.executeQuery()) {
            while (rs.next()) out.add(date(rs, 1));
        }
        return out;
    }

    private String parquetGlob(String dataset) {
        Path dir = root.resolve(dataset);
        boolean direct = false;
        try (var s = Files.list(dir)) {
            direct = s.anyMatch(p -> Files.isRegularFile(p)
                && p.getFileName().toString().endsWith(".parquet"));
        } catch (Exception ignored) { }
        String base = dir.toAbsolutePath().normalize().toString().replace('\\', '/');
        return direct ? base + "/*.parquet" : base + "/**/*.parquet";
    }

    private final class ConnectionLease implements AutoCloseable {
        final Connection connection;
        private boolean released;
        ConnectionLease(Connection connection) { this.connection = connection; }
        @Override public void close() {
            if (released) return;
            released = true;
            releaseConnection(connection);
        }
    }

    private ConnectionLease leaseConnection() {
        return new ConnectionLease(borrowConnection());
    }

    private Connection borrowConnection() {
        if (closed) throw new IllegalStateException("DuckDB analytics reader 已关闭");
        try {
            connectionSlots.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("DuckDB analytics 获取连接被中断", e);
        }
        Connection c = idleConnections.poll();
        if (c != null) return c;
        try {
            return open();
        } catch (RuntimeException e) {
            connectionSlots.release();
            throw e;
        }
    }

    private void releaseConnection(Connection c) {
        if (c == null) return;
        if (closed) {
            try { c.close(); } catch (Exception e) {
                LOG.debug("DuckDB analytics connection close failed: {}", e.getMessage());
            }
        } else {
            idleConnections.offer(c);
        }
        connectionSlots.release();
    }

    private Connection open() {
        try {
            Class.forName("org.duckdb.DuckDBDriver");
            Connection c = DriverManager.getConnection("jdbc:duckdb:");
            try (var st = c.createStatement()) {
                String mem = System.getProperty("analytics.duckdb.memoryLimit", "1GB").trim();
                st.execute("SET memory_limit='" + mem.replace("'", "''") + "'");
                int threads = 2;
                String t = System.getProperty("analytics.duckdb.threads");
                if (t != null && !t.isBlank()) {
                    try { threads = Math.max(1, Math.min(16, Integer.parseInt(t.strip()))); }
                    catch (NumberFormatException ignored) { }
                }
                st.execute("SET threads=" + threads);
                Path temp = System.getProperty("analytics.duckdb.tempDir") != null
                        && !System.getProperty("analytics.duckdb.tempDir").isBlank()
                    ? Path.of(System.getProperty("analytics.duckdb.tempDir"))
                    : root.resolve("tmp");
                Files.createDirectories(temp);
                st.execute("SET temp_directory='"
                    + temp.toAbsolutePath().toString().replace('\\', '/').replace("'", "''") + "'");
            }
            return c;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB 连接创建失败: " + e.getMessage(), e);
        }
    }

    private static String sql(String s) { return s.replace('?', '?'); }

    private static PreparedStatement prepare(Connection c, String sql, Object... args)
            throws Exception {
        PreparedStatement ps = c.prepareStatement(sql);
        for (int i = 0; i < args.length; i++) {
            Object a = args[i];
            if (a == null) ps.setObject(i + 1, null);
            else if (a instanceof LocalDate d) ps.setString(i + 1, d.toString());
            else ps.setObject(i + 1, a);
        }
        return instrument(ps, datasetOf(args));
    }

    private static String datasetOf(Object[] args) {
        if (args == null || args.length == 0 || !(args[0] instanceof String s) || s.isBlank()) {
            return "unknown";
        }
        String p = s.replace('\\', '/');
        for (String ds : KNOWN_DATASETS) {
            if (p.equals(ds) || p.endsWith("/" + ds) || p.contains("/" + ds + "/")) return ds;
        }
        return "unknown";
    }

    private static PreparedStatement instrument(PreparedStatement raw, String dataset) {
        return (PreparedStatement) Proxy.newProxyInstance(
            DuckDbAnalyticsReader.class.getClassLoader(),
            new Class<?>[]{PreparedStatement.class},
            (proxy, method, margs) -> {
                String name = method.getName();
                if (!(name.equals("executeQuery") || name.equals("execute")
                        || name.equals("executeUpdate"))) {
                    try {
                        return method.invoke(raw, margs);
                    } catch (InvocationTargetException e) {
                        throw e.getCause() != null ? e.getCause() : e;
                    }
                }
                long t0 = System.nanoTime();
                boolean ok = false;
                Throwable failure = null;
                try {
                    Object result = method.invoke(raw, margs);
                    ok = true;
                    return result;
                } catch (InvocationTargetException e) {
                    failure = e.getCause() != null ? e.getCause() : e;
                    throw failure;
                } finally {
                    long nanos = System.nanoTime() - t0;
                    METRICS.recordRead(dataset, nanos, ok, failure);
                    if (!ok) METRICS.recordFallback(dataset, "queryError");
                }
            });
    }

    private static LocalDate date(ResultSet rs, int idx) throws Exception {
        Object o = rs.getObject(idx);
        if (o == null) return null;
        if (o instanceof LocalDate d) return d;
        if (o instanceof java.sql.Date d) return d.toLocalDate();
        if (o instanceof java.sql.Timestamp ts) return ts.toLocalDateTime().toLocalDate();
        String s = o.toString();
        return s.isBlank() ? null : LocalDate.parse(s.substring(0, Math.min(10, s.length())));
    }

    private static BigDecimal dec(ResultSet rs, int idx) throws Exception {
        Object o = rs.getObject(idx);
        if (o == null) return null;
        if (o instanceof BigDecimal b) return b;
        return new BigDecimal(o.toString());
    }

    private static String str(ResultSet rs, int idx) throws Exception {
        Object o = rs.getObject(idx);
        return o == null ? null : o.toString();
    }

    private static long lng(ResultSet rs, int idx) throws Exception {
        Object o = rs.getObject(idx);
        if (o == null) return 0L;
        if (o instanceof Boolean b) return b ? 1L : 0L;
        return ((Number) o).longValue();
    }

    /** 原始日/周/月线（NONE 口径）；数据集缺失返回 null。 */
    public List<KLineBar> queryRaw(String code, Market market, KLineStore.Period period,
                                   LocalDate from, LocalDate to) {
        String ds = switch (period) {
            case DAILY -> "kline_daily";
            case WEEKLY -> "kline_weekly";
            case MONTHLY -> "kline_monthly";
        };
        if (!hasDataset(ds)) return null;
        String sql = "SELECT trade_date, open, high, low, close, volume, amount "
            + "FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE market = ? AND code = ? AND trade_date BETWEEN CAST(? AS DATE) AND CAST(? AS DATE) "
            + "AND year BETWEEN " + from.getYear() + " AND " + to.getYear() + " "
            + "ORDER BY trade_date";
        try (var lease = leaseConnection(); var ps = prepare(lease.connection, sql, parquetGlob(ds), market.name(), code,
                from.toString(), to.toString());
             var rs = ps.executeQuery()) {
            var out = new ArrayList<KLineBar>();
            while (rs.next()) {
                var bar = new KLineStore.Bar(date(rs, 1), dec(rs, 2), dec(rs, 3), dec(rs, 4),
                    dec(rs, 5), lng(rs, 6), dec(rs, 7), KLineStore.ADJUST_NONE);
                if (KLineStore.isValidBar(bar)) out.add(bar);
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB queryRaw 失败: " + e.getMessage(), e);
        }
    }

    /** 指数 K 线（无复权）；数据集缺失返回 null。 */
    public List<KLineBar> queryIndex(String code, LocalDate from, LocalDate to) {
        if (!hasDataset("kline_index")) return null;
        String sql = "SELECT trade_date, open, high, low, close, volume "
            + "FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE code = ? AND trade_date BETWEEN CAST(? AS DATE) AND CAST(? AS DATE) "
            + "AND year BETWEEN " + from.getYear() + " AND " + to.getYear() + " "
            + "ORDER BY trade_date";
        try (var lease = leaseConnection(); var ps = prepare(lease.connection, sql, parquetGlob("kline_index"), code,
                from.toString(), to.toString());
             var rs = ps.executeQuery()) {
            var out = new ArrayList<KLineBar>();
            while (rs.next()) {
                out.add(new IndexKLineStore.Bar(date(rs, 1), dec(rs, 2), dec(rs, 3),
                    dec(rs, 4), dec(rs, 5), lng(rs, 6)));
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB queryIndex 失败: " + e.getMessage(), e);
        }
    }

    public LocalDate latestIndexDate(String code) {
        if (!hasDataset("kline_index")) return null;
        String sql = "SELECT MAX(trade_date) FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE code = ?";
        try (var lease = leaseConnection(); var ps = prepare(lease.connection, sql, parquetGlob("kline_index"), code);
             var rs = ps.executeQuery()) {
            return rs.next() ? date(rs, 1) : null;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB latestIndexDate 失败: " + e.getMessage(), e);
        }
    }

    /** 单股因子序列；数据集缺失返回 null。 */
    public List<AdjustmentFactorStore.Factor> factors(String code, Market market) {
        return factors(code, market, null, null);
    }

    /** 单股因子序列（可按日期范围裁剪 hive year 分区）；数据集缺失返回 null。 */
    public List<AdjustmentFactorStore.Factor> factors(String code, Market market,
                                                      LocalDate from, LocalDate to) {
        if (!hasDataset("factor_daily")) return null;
        String sql = "SELECT trade_date, factor FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE market = ? AND code = ? AND factor > 0";
        var args = new ArrayList<Object>();
        args.add(parquetGlob("factor_daily"));
        args.add(market.name());
        args.add(code);
        if (from != null) {
            sql += " AND trade_date >= CAST(? AS DATE)";
            args.add(from.toString());
        }
        if (to != null) {
            sql += " AND trade_date <= CAST(? AS DATE)";
            args.add(to.toString());
        }
        if (from != null && to != null) {
            sql += " AND year BETWEEN " + from.getYear() + " AND " + to.getYear();
        } else if (from != null) {
            sql += " AND year >= " + from.getYear();
        } else if (to != null) {
            sql += " AND year <= " + to.getYear();
        }
        sql += " ORDER BY trade_date";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, args.toArray());
             var rs = ps.executeQuery()) {
            var out = new ArrayList<AdjustmentFactorStore.Factor>();
            while (rs.next()) {
                out.add(new AdjustmentFactorStore.Factor(date(rs, 1), dec(rs, 2)));
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB factors 失败 [" + parquetGlob("factor_daily") + "]: " + e.getMessage(), e);
        }
    }

    /** 区间内全部代码的复权因子（一次扫描，供因子运行批量预取）；数据集缺失返回 null。 */
    public Map<String, List<AdjustmentFactorStore.Factor>> factorsByRange(
            Market market, LocalDate from, LocalDate to) {
        if (!hasDataset("factor_daily")) return null;
        String sql = "SELECT code, trade_date, factor FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE market = ? AND factor > 0 "
            + "AND trade_date BETWEEN CAST(? AS DATE) AND CAST(? AS DATE) "
            + "AND year BETWEEN " + from.getYear() + " AND " + to.getYear() + " "
            + "ORDER BY code, trade_date";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("factor_daily"),
                 market.name(), from.toString(), to.toString());
             var rs = ps.executeQuery()) {
            var out = new LinkedHashMap<String, List<AdjustmentFactorStore.Factor>>();
            while (rs.next()) {
                String code = str(rs, 1);
                LocalDate d = date(rs, 2);
                BigDecimal factor = dec(rs, 3);
                if (code == null || d == null || factor == null) continue;
                out.computeIfAbsent(code, k -> new ArrayList<>())
                    .add(new AdjustmentFactorStore.Factor(d, factor));
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB factorsByRange 失败: " + e.getMessage(), e);
        }
    }

    /** 每只股票不晚于 asOf 的最近复权因子；数据集缺失返回 null。 */
    public Map<String, BigDecimal> anchorFactors(Market market, LocalDate asOf) {
        if (!hasDataset("factor_daily")) return null;
        String sql = "SELECT code, arg_max(factor, trade_date) AS f "
            + "FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE market = ? AND factor > 0 AND trade_date <= CAST(? AS DATE) "
            + "AND year <= " + asOf.getYear() + " GROUP BY code";
        try (var lease = leaseConnection(); var ps = prepare(lease.connection, sql, parquetGlob("factor_daily"),
                market.name(), asOf.toString());
             var rs = ps.executeQuery()) {
            var out = new HashMap<String, BigDecimal>();
            while (rs.next()) {
                var f = dec(rs, 2);
                if (f != null && f.signum() > 0) out.put(str(rs, 1), f);
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB anchorFactors 失败: " + e.getMessage(), e);
        }
    }

    /** 批量 K 线（与 KLineStore.BatchResult 同口径）；数据集缺失返回 null。 */
    public KLineStore.BatchResult batchQuery(Market market, KLineStore.Period period,
                                             LocalDate from, LocalDate to, String adjust,
                                             LocalDate asOf) {
        String ds = switch (period) {
            case DAILY -> "kline_daily";
            case WEEKLY -> "kline_weekly";
            case MONTHLY -> "kline_monthly";
        };
        if (!hasDataset(ds)) return null;
        if (adjust == null || KLineStore.ADJUST_NONE.equals(adjust)) {
            String sql = "SELECT code, trade_date, open, high, low, close, volume, amount "
                + "FROM read_parquet(?, hive_partitioning=true) "
                + "WHERE market = ? AND trade_date BETWEEN CAST(? AS DATE) AND CAST(? AS DATE) "
                + "AND year BETWEEN " + from.getYear() + " AND " + to.getYear() + " "
                + "ORDER BY trade_date, code";
            try (var lease = leaseConnection(); var ps = prepare(lease.connection, sql, parquetGlob(ds), market.name(),
                    from.toString(), to.toString());
                 var rs = ps.executeQuery()) {
                var map = new LinkedHashMap<String, List<KLineBar>>();
                while (rs.next()) {
                    var bar = new KLineStore.Bar(date(rs, 2), dec(rs, 3), dec(rs, 4), dec(rs, 5),
                        dec(rs, 6), lng(rs, 7), dec(rs, 8), KLineStore.ADJUST_NONE);
                    if (KLineStore.isValidBar(bar)) {
                        map.computeIfAbsent(str(rs, 1), k -> new ArrayList<>()).add(bar);
                    }
                }
                return new KLineStore.BatchResult(map);
            } catch (Exception e) {
                throw new IllegalStateException("DuckDB batchQuery(raw) 失败: " + e.getMessage(), e);
            }
        }
        if (!hasDataset("factor_daily")) return null;
        boolean hfq = KLineStore.ADJUST_HFQ.equals(adjust);
        boolean qfqAsOf = !hfq && asOf != null && KLineStore.ADJUST_QFQ.equals(adjust);
        int factorUpperYear = qfqAsOf ? asOf.getYear() : to.getYear();
        String sql = "WITH k AS ("
            + " SELECT code, trade_date, open, high, low, close, volume, amount"
            + " FROM read_parquet(?, hive_partitioning=true)"
            + " WHERE market = ? AND trade_date BETWEEN CAST(? AS DATE) AND CAST(? AS DATE)"
            + " AND year BETWEEN " + from.getYear() + " AND " + to.getYear()
            + (qfqAsOf ? " AND trade_date <= CAST(? AS DATE)" : "")
            + "), f AS ("
            + " SELECT code, trade_date, factor FROM read_parquet(?, hive_partitioning=true)"
            + " WHERE market = ? AND factor > 0 AND year <= " + factorUpperYear
            + (qfqAsOf ? " AND trade_date <= CAST(? AS DATE)" : "")
            + "), a AS (SELECT code, arg_max(factor, trade_date) AS anchor FROM f GROUP BY code),"
            + " j AS ("
            + "   SELECT k.code, k.trade_date, k.open, k.high, k.low, k.close, k.volume, k.amount,"
            + "          f.factor, a.anchor"
            + "   FROM k ASOF LEFT JOIN f ON k.code = f.code AND k.trade_date >= f.trade_date"
            + "   LEFT JOIN a ON a.code = k.code)"
            + ", m AS (SELECT code, MIN(factor) AS min_factor FROM j GROUP BY code)"
            + " SELECT j.code, j.trade_date, j.open, j.high, j.low, j.close, j.volume, j.amount,"
            + "        j.factor, j.anchor, m.min_factor"
            + " FROM j JOIN m ON m.code = j.code ORDER BY j.trade_date, j.code";
        var args = new ArrayList<Object>();
        args.add(parquetGlob(ds)); args.add(market.name()); args.add(from.toString());
        args.add(to.toString());
        if (qfqAsOf) args.add(asOf.toString());
        args.add(parquetGlob("factor_daily")); args.add(market.name());
        if (qfqAsOf) args.add(asOf.toString());
        try (var lease = leaseConnection(); var ps = prepare(lease.connection, sql, args.toArray());
             var rs = ps.executeQuery()) {
            var map = new LinkedHashMap<String, List<KLineBar>>();
            var missing = new HashSet<String>();
            while (rs.next()) {
                String code = str(rs, 1);
                LocalDate d = date(rs, 2);
                BigDecimal factor = dec(rs, 9);
                BigDecimal anchor = dec(rs, 10);
                BigDecimal minFactor = dec(rs, 11);
                if (factor == null || factor.signum() <= 0
                        || (qfqAsOf && (anchor == null || anchor.signum() <= 0))
                        || (hfq && (minFactor == null || minFactor.signum() <= 0))) {
                    missing.add(code);
                    continue;
                }
                BigDecimal g;
                if (qfqAsOf) {
                    g = factor.divide(anchor, 12, RoundingMode.HALF_UP);
                } else if (hfq) {
                    g = factor.divide(minFactor, 12, RoundingMode.HALF_UP);
                } else {
                    g = factor;
                }
                var bar = new KLineStore.Bar(d,
                    scale4(dec(rs, 3), g), scale4(dec(rs, 4), g),
                    scale4(dec(rs, 5), g), scale4(dec(rs, 6), g),
                    lng(rs, 7), dec(rs, 8), adjust);
                if (KLineStore.isValidBar(bar)) {
                    map.computeIfAbsent(code, k -> new ArrayList<>()).add(bar);
                }
            }
            if (!missing.isEmpty()) {
                map.keySet().removeAll(missing);
                if (qfqAsOf) {
                    throw new KLineStore.FactorCoverageException(
                        "KLineStore batch PIT QFQ 因子覆盖不足/缺锚(" + missing.size() + " 只): "
                            + missing);
                }
            }
            return new KLineStore.BatchResult(map);
        } catch (KLineStore.FactorCoverageException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB batchQuery 失败: " + e.getMessage(), e);
        }
    }

    private static BigDecimal scale4(BigDecimal v, BigDecimal factor) {
        if (v == null) return null;
        return v.multiply(factor).setScale(4, RoundingMode.HALF_UP);
    }

    // ═══════════════════════════════════════════════════════════════
    // API 横截面 / 统计读取（K 线 Parquet）
    // ═══════════════════════════════════════════════════════════════

    private static String klineDataset(KLineStore.Period period) {
        return switch (period) {
            case DAILY -> "kline_daily";
            case WEEKLY -> "kline_weekly";
            case MONTHLY -> "kline_monthly";
        };
    }

    public Map<String, BigDecimal[]> latestTwoCloses(Market market,
                                                                  KLineStore.Period period) {
        String ds = klineDataset(period);
        if (!hasDataset(ds)) return null;
        String g = parquetGlob(ds);
        String yf = latestYearFilter(ds, 2);
        try {
            var dates = distinctTradeDates(g, market.name(), 2, yf);
            if (dates.isEmpty() && !yf.isEmpty()) {
                dates = distinctTradeDates(g, market.name(), 2, "");
            }
            var out = new LinkedHashMap<String, BigDecimal[]>();
            if (dates.isEmpty()) return out;
            LocalDate latest = dates.get(0);
            LocalDate prev = dates.size() > 1 ? dates.get(1) : null;
            String df = " AND year BETWEEN " + (prev != null ? prev.getYear() : latest.getYear())
                + " AND " + latest.getYear();
            try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                    "SELECT code, trade_date, close FROM read_parquet(?, hive_partitioning=true) "
                        + "WHERE market = ? AND trade_date IN (CAST(? AS DATE), CAST(? AS DATE))" + df,
                    g, market.name(), latest.toString(),
                    (prev != null ? prev : latest).toString());
                 var rs = ps.executeQuery()) {
                while (rs.next()) {
                    String code = str(rs, 1);
                    LocalDate d = date(rs, 2);
                    BigDecimal close = dec(rs, 3);
                    if (code == null || d == null || close == null) continue;
                    var slot = out.computeIfAbsent(code, k -> new BigDecimal[2]);
                    if (d.equals(latest)) slot[0] = close; else slot[1] = close;
                }
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB latestTwoCloses 失败: " + e.getMessage(), e);
        }
    }

    public List<KLineStore.CodeBar> recentDailyBars(Market market,
                                                                 KLineStore.Period period,
                                                                 int tradingDays) {
        String ds = klineDataset(period);
        if (!hasDataset(ds)) return null;
        String g = parquetGlob(ds);
        int limit = Math.max(1, tradingDays);
        String yf = latestYearFilter(ds, Math.max(2, limit / 200 + 2));
        try {
            var dates = distinctTradeDates(g, market.name(), limit, yf);
            if (!yf.isEmpty() && dates.size() < limit) {
                dates = distinctTradeDates(g, market.name(), limit, "");
            }
            var out = new ArrayList<KLineStore.CodeBar>();
            if (dates.isEmpty()) return out;
            LocalDate from = dates.get(dates.size() - 1);
            LocalDate to = dates.get(0);
            try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                    "SELECT code, trade_date, close, volume FROM read_parquet(?, hive_partitioning=true) "
                        + "WHERE market = ? AND trade_date BETWEEN CAST(? AS DATE) AND CAST(? AS DATE) "
                        + "AND year BETWEEN " + from.getYear() + " AND " + to.getYear() + " "
                        + "ORDER BY code, trade_date",
                    g, market.name(), from.toString(), to.toString());
                 var rs = ps.executeQuery()) {
                while (rs.next()) {
                    String code = str(rs, 1);
                    LocalDate d = date(rs, 2);
                    BigDecimal close = dec(rs, 3);
                    if (code != null && d != null && close != null) {
                        out.add(new KLineStore.CodeBar(code, d, close, lng(rs, 4)));
                    }
                }
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB recentDailyBars 失败: " + e.getMessage(), e);
        }
    }

    public List<KLineStore.CodeClose> recentDailyCloses(Market market,
                                                                     KLineStore.Period period,
                                                                     int tradingDays) {
        String ds = klineDataset(period);
        if (!hasDataset(ds)) return null;
        String g = parquetGlob(ds);
        int limit = Math.max(1, tradingDays);
        String yf = latestYearFilter(ds, Math.max(2, limit / 200 + 2));
        try {
            var dates = distinctTradeDates(g, market.name(), limit, yf);
            if (!yf.isEmpty() && dates.size() < limit) {
                dates = distinctTradeDates(g, market.name(), limit, "");
            }
            var out = new ArrayList<KLineStore.CodeClose>();
            if (dates.isEmpty()) return out;
            LocalDate from = dates.get(dates.size() - 1);
            LocalDate to = dates.get(0);
            try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                    "SELECT code, trade_date, close FROM read_parquet(?, hive_partitioning=true) "
                        + "WHERE market = ? AND trade_date BETWEEN CAST(? AS DATE) AND CAST(? AS DATE) "
                        + "AND year BETWEEN " + from.getYear() + " AND " + to.getYear() + " "
                        + "ORDER BY code, trade_date",
                    g, market.name(), from.toString(), to.toString());
                 var rs = ps.executeQuery()) {
                while (rs.next()) {
                    String code = str(rs, 1);
                    LocalDate d = date(rs, 2);
                    BigDecimal close = dec(rs, 3);
                    if (code != null && d != null && close != null) {
                        out.add(new KLineStore.CodeClose(code, d, close));
                    }
                }
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB recentDailyCloses 失败: " + e.getMessage(), e);
        }
    }

    public Optional<LocalDate> maxTradeDate(Market market, KLineStore.Period period) {
        String ds = klineDataset(period);
        if (!hasDataset(ds)) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT MAX(trade_date) FROM read_parquet(?, hive_partitioning=true) "
                    + "WHERE market = ?", parquetGlob(ds), market.name());
             var rs = ps.executeQuery()) {
            return Optional.ofNullable(rs.next() ? date(rs, 1) : null);
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB maxTradeDate 失败: " + e.getMessage(), e);
        }
    }

    public Optional<LocalDate> latestDate(String code, Market market,
                                                       KLineStore.Period period) {
        String ds = klineDataset(period);
        if (!hasDataset(ds)) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT MAX(trade_date) FROM read_parquet(?, hive_partitioning=true) "
                    + "WHERE market = ? AND code = ?", parquetGlob(ds), market.name(), code);
             var rs = ps.executeQuery()) {
            return Optional.ofNullable(rs.next() ? date(rs, 1) : null);
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB latestDate 失败: " + e.getMessage(), e);
        }
    }

    public Optional<LocalDate> earliestDate(String code, Market market,
                                                         KLineStore.Period period) {
        String ds = klineDataset(period);
        if (!hasDataset(ds)) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT MIN(trade_date) FROM read_parquet(?, hive_partitioning=true) "
                    + "WHERE market = ? AND code = ?", parquetGlob(ds), market.name(), code);
             var rs = ps.executeQuery()) {
            return Optional.ofNullable(rs.next() ? date(rs, 1) : null);
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB earliestDate 失败: " + e.getMessage(), e);
        }
    }

    public Integer countKLine(String code, Market market, KLineStore.Period period) {
        String ds = klineDataset(period);
        if (!hasDataset(ds)) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT COUNT(*) FROM read_parquet(?, hive_partitioning=true) "
                    + "WHERE market = ? AND code = ?", parquetGlob(ds), market.name(), code);
             var rs = ps.executeQuery()) {
            return rs.next() ? (int) lng(rs, 1) : 0;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB countKLine 失败: " + e.getMessage(), e);
        }
    }

    public Integer countDistinctCodes(Market market, KLineStore.Period period,
                                                   LocalDate from) {
        String ds = klineDataset(period);
        if (!hasDataset(ds)) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT COUNT(DISTINCT code) FROM read_parquet(?, hive_partitioning=true) "
                    + "WHERE market = ? AND trade_date >= CAST(? AS DATE) AND year >= " + from.getYear(),
                parquetGlob(ds), market.name(), from.toString());
             var rs = ps.executeQuery()) {
            return rs.next() ? (int) lng(rs, 1) : 0;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB countDistinctCodes 失败: " + e.getMessage(), e);
        }
    }

    public Map<String, LocalDate> latestDatesByCode(Market market,
                                                                 KLineStore.Period period,
                                                                 LocalDate from) {
        String ds = klineDataset(period);
        if (!hasDataset(ds)) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT code, MAX(trade_date) FROM read_parquet(?, hive_partitioning=true) "
                    + "WHERE market = ? AND trade_date >= CAST(? AS DATE) AND year >= " + from.getYear()
                    + " GROUP BY code",
                parquetGlob(ds), market.name(), from.toString());
             var rs = ps.executeQuery()) {
            var out = new LinkedHashMap<String, LocalDate>();
            while (rs.next()) {
                String code = str(rs, 1);
                LocalDate d = date(rs, 2);
                if (code != null && d != null) out.put(code, d);
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB latestDatesByCode 失败: " + e.getMessage(), e);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 基本面（fin_data_versions Parquet）
    // ═══════════════════════════════════════════════════════════════

    private static final String FIN_COLUMNS =
        "code, report_date, visible_date, revision_id, observed_date, publish_date, "
        + "revenue, net_profit, roe, eps, bps, gross_margin, net_margin, debt_ratio, "
        + "current_ratio, revenue_yoy, profit_yoy, op_cf_ps, total_assets, total_equity";
    private static final String FIN_ORDER =
        "visible_date DESC, observed_date DESC, "
        + "CASE WHEN revision_id = 'legacy' THEN 1 ELSE 0 END, revision_id DESC";

    private static FinDataEntity finEntity(ResultSet rs) throws Exception {
        return new FinDataEntity(
            str(rs, 1), date(rs, 2), date(rs, 6),
            dec(rs, 7), dec(rs, 8), dec(rs, 9), dec(rs, 10), dec(rs, 11),
            dec(rs, 12), dec(rs, 13), dec(rs, 14), dec(rs, 15),
            dec(rs, 16), dec(rs, 17), dec(rs, 18), dec(rs, 19), dec(rs, 20),
            date(rs, 3), date(rs, 5));
    }

    public List<FinDataEntity> queryRows(String code) {
        if (!hasDataset("fin_data_versions")) return null;
        String sql = "SELECT " + FIN_COLUMNS.replace("code, ", "code, ")
            + " FROM (SELECT " + FIN_COLUMNS.replace("code, ", "code, ")
            + ", ROW_NUMBER() OVER (PARTITION BY report_date ORDER BY " + FIN_ORDER + ") AS rn"
            + " FROM read_parquet(?, hive_partitioning=true) WHERE code = ?) q"
            + " WHERE rn = 1 ORDER BY report_date";
        try (var lease = leaseConnection(); var ps = prepare(lease.connection, sql, parquetGlob("fin_data_versions"), code);
             var rs = ps.executeQuery()) {
            var out = new ArrayList<FinDataEntity>();
            while (rs.next()) out.add(finEntity(rs));
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB queryRows 失败: " + e.getMessage(), e);
        }
    }

    /** 全部财报修订（含 future observed_date 的更正），供调用方按 as-of 选择。 */
    public List<FinDataEntity> queryRowsAllRevisions(String code) {
        if (!hasDataset("fin_data_versions")) return null;
        String sql = "SELECT " + FIN_COLUMNS
            + " FROM read_parquet(?, hive_partitioning=true) WHERE code = ?"
            + " ORDER BY report_date DESC, " + FIN_ORDER;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection, sql,
                parquetGlob("fin_data_versions"), code);
             var rs = ps.executeQuery()) {
            var out = new ArrayList<FinDataEntity>();
            while (rs.next()) out.add(finEntity(rs));
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB queryRowsAllRevisions 失败: " + e.getMessage(), e);
        }
    }

    /** 全市场每代码按 report_date 去重后的最新可见修订（等价逐码 queryRows 的批量版）。 */
    public Map<String, List<FinDataEntity>> queryRowsByCode() {
        if (!hasDataset("fin_data_versions")) return null;
        String sql = "SELECT " + FIN_COLUMNS
            + " FROM (SELECT " + FIN_COLUMNS
            + ", ROW_NUMBER() OVER (PARTITION BY code, report_date ORDER BY " + FIN_ORDER
            + ") AS rn FROM read_parquet(?, hive_partitioning=true)) q"
            + " WHERE rn = 1 ORDER BY code, report_date";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("fin_data_versions"));
             var rs = ps.executeQuery()) {
            var out = new LinkedHashMap<String, List<FinDataEntity>>();
            while (rs.next()) {
                var e = finEntity(rs);
                out.computeIfAbsent(e.code(), k -> new ArrayList<>()).add(e);
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB queryRowsByCode 失败: " + e.getMessage(), e);
        }
    }

    public Map<String, List<FinDataEntity>> loadAllRows() {
        if (!hasDataset("fin_data_versions")) return null;
        String sql = "SELECT " + FIN_COLUMNS
            + " FROM read_parquet(?, hive_partitioning=true) "
            + "ORDER BY code, report_date DESC, " + FIN_ORDER;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection, sql, parquetGlob("fin_data_versions"));
             var rs = ps.executeQuery()) {
            var out = new LinkedHashMap<String, List<FinDataEntity>>();
            while (rs.next()) {
                var e = finEntity(rs);
                out.computeIfAbsent(e.code(), k -> new ArrayList<>()).add(e);
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB loadAllRows 失败: " + e.getMessage(), e);
        }
    }

    public List<String> queryHistory(String code, LocalDate asOf, int publishLagDays,
                                     int maxQuarters) {
        if (!hasDataset("fin_data_versions")) return null;
        String cutoff = asOf.minusDays(publishLagDays).toString();
        String where = " WHERE code = ? AND ("
            + " (observed_date IS NOT NULL AND observed_date <= CAST(? AS DATE))"
            + " OR (observed_date IS NULL AND publish_date IS NOT NULL"
            + "     AND publish_date <= CAST(? AS DATE))"
            + " OR (observed_date IS NULL AND publish_date IS NULL"
            + "     AND report_date <= CAST(? AS DATE)))";
        String sql = "SELECT " + FIN_COLUMNS + " FROM ("
            + " SELECT " + FIN_COLUMNS + ", ROW_NUMBER() OVER (PARTITION BY report_date"
            + " ORDER BY " + FIN_ORDER + ") AS rn"
            + " FROM read_parquet(?, hive_partitioning=true)" + where + ") q"
            + " WHERE rn = 1 ORDER BY report_date DESC LIMIT ?";
        try (var lease = leaseConnection(); var ps = prepare(lease.connection, sql, parquetGlob("fin_data_versions"),
                code, asOf.toString(), asOf.toString(), cutoff, maxQuarters);
             var rs = ps.executeQuery()) {
            var out = new ArrayList<String>();
            while (rs.next()) out.add(FundamentalsStore.formatAsJsonl(finEntity(rs)));
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB queryHistory 失败: " + e.getMessage(), e);
        }
    }

    public FinDataEntity queryLatest(String code, LocalDate asOf, int publishLagDays) {
        if (!hasDataset("fin_data_versions")) return null;
        String cutoff = asOf.minusDays(publishLagDays).toString();
        String where = " WHERE code = ? AND ("
            + " (observed_date IS NOT NULL AND observed_date <= CAST(? AS DATE))"
            + " OR (observed_date IS NULL AND publish_date IS NOT NULL"
            + "     AND publish_date <= CAST(? AS DATE))"
            + " OR (observed_date IS NULL AND publish_date IS NULL"
            + "     AND report_date <= CAST(? AS DATE)))";
        String sql = "SELECT " + FIN_COLUMNS + " FROM ("
            + " SELECT " + FIN_COLUMNS + ", ROW_NUMBER() OVER (PARTITION BY report_date"
            + " ORDER BY " + FIN_ORDER + ") AS rn"
            + " FROM read_parquet(?, hive_partitioning=true)" + where + ") q"
            + " WHERE rn = 1 ORDER BY report_date DESC LIMIT 1";
        try (var lease = leaseConnection(); var ps = prepare(lease.connection, sql, parquetGlob("fin_data_versions"),
                code, asOf.toString(), asOf.toString(), cutoff);
             var rs = ps.executeQuery()) {
            return rs.next() ? finEntity(rs) : null;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB queryLatest 失败: " + e.getMessage(), e);
        }
    }
    public List<FundamentalsStore.CoverageRow> coverageRows() {
        if (!hasDataset("fin_data_versions")) return null;
        String sql = "SELECT code, MIN(report_date), MAX(report_date), "
            + "COUNT(DISTINCT report_date) FROM read_parquet(?, hive_partitioning=true) "
            + "GROUP BY code ORDER BY code";
        try (var lease = leaseConnection(); var ps = prepare(lease.connection, sql, parquetGlob("fin_data_versions"));
             var rs = ps.executeQuery()) {
            var out = new ArrayList<FundamentalsStore.CoverageRow>();
            while (rs.next()) {
                out.add(new FundamentalsStore.CoverageRow(str(rs, 1), date(rs, 2),
                    date(rs, 3), (int) lng(rs, 4)));
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB coverageRows 失败: " + e.getMessage(), e);
        }
    }

    public Set<LocalDate> quarterEnds(String code) {
        if (!hasDataset("fin_data_versions")) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT DISTINCT report_date FROM read_parquet(?, hive_partitioning=true) "
                    + "WHERE code = ? ORDER BY report_date",
                parquetGlob("fin_data_versions"), code);
             var rs = ps.executeQuery()) {
            var out = new HashSet<LocalDate>();
            while (rs.next()) {
                LocalDate d = date(rs, 1);
                if (d != null) out.add(d);
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB quarterEnds 失败: " + e.getMessage(), e);
        }
    }

    public Optional<LocalDate> earliestReportDate(String code) {
        if (!hasDataset("fin_data_versions")) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT MIN(report_date) FROM read_parquet(?, hive_partitioning=true) "
                    + "WHERE code = ?", parquetGlob("fin_data_versions"), code);
             var rs = ps.executeQuery()) {
            return Optional.ofNullable(rs.next() ? date(rs, 1) : null);
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB earliestReportDate 失败: " + e.getMessage(), e);
        }
    }

    public Optional<LocalDate> latestReportDate(String code) {
        if (!hasDataset("fin_data_versions")) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT MAX(report_date) FROM read_parquet(?, hive_partitioning=true) "
                    + "WHERE code = ?", parquetGlob("fin_data_versions"), code);
             var rs = ps.executeQuery()) {
            return Optional.ofNullable(rs.next() ? date(rs, 1) : null);
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB latestReportDate 失败: " + e.getMessage(), e);
        }
    }

    public Integer countReports(String code) {
        if (!hasDataset("fin_data_versions")) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT COUNT(DISTINCT report_date) FROM read_parquet(?, hive_partitioning=true) "
                    + "WHERE code = ?", parquetGlob("fin_data_versions"), code);
             var rs = ps.executeQuery()) {
            return rs.next() ? (int) lng(rs, 1) : 0;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB countReports 失败: " + e.getMessage(), e);
        }
    }

    public Integer totalReportCount() {
        if (!hasDataset("fin_data_versions")) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT COUNT(*) FROM (SELECT DISTINCT code, report_date "
                    + "FROM read_parquet(?, hive_partitioning=true)) q",
                parquetGlob("fin_data_versions"));
             var rs = ps.executeQuery()) {
            return rs.next() ? (int) lng(rs, 1) : 0;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB totalReportCount 失败: " + e.getMessage(), e);
        }
    }

    public Boolean latestHasPublishDate(String code) {
        if (!hasDataset("fin_data_versions")) return null;
        String sql = "SELECT report_date, publish_date FROM ("
            + " SELECT report_date, publish_date, ROW_NUMBER() OVER (PARTITION BY report_date"
            + " ORDER BY " + FIN_ORDER + ") AS rn"
            + " FROM read_parquet(?, hive_partitioning=true) WHERE code = ?) q"
            + " WHERE rn = 1 ORDER BY report_date DESC LIMIT 1";
        try (var lease = leaseConnection(); var ps = prepare(lease.connection, sql, parquetGlob("fin_data_versions"), code);
             var rs = ps.executeQuery()) {
            return rs.next() && date(rs, 2) != null;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB latestHasPublishDate 失败: " + e.getMessage(), e);
        }
    }

    public Integer missingPublishDateCount(String code) {
        if (!hasDataset("fin_data_versions")) return null;
        String sql = "SELECT COUNT(*) FROM ("
            + " SELECT publish_date, ROW_NUMBER() OVER (PARTITION BY report_date"
            + " ORDER BY " + FIN_ORDER + ") AS rn"
            + " FROM read_parquet(?, hive_partitioning=true) WHERE code = ?) q"
            + " WHERE rn = 1 AND publish_date IS NULL";
        try (var lease = leaseConnection(); var ps = prepare(lease.connection, sql, parquetGlob("fin_data_versions"), code);
             var rs = ps.executeQuery()) {
            return rs.next() ? (int) lng(rs, 1) : 0;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB missingPublishDateCount 失败: " + e.getMessage(), e);
        }
    }

    public Optional<Instant> latestFetchedAt(String code) {
        if (!hasDataset("fin_data_versions")) return null;
        // Must match the SQLite fin_data view: first keep only the latest revision
        // for each report_date, then take MAX(fetched_at). A superseded revision must
        // not make the cache look newer than the data actually served.
        String sql = "SELECT MAX(fetched_at) FROM ("
            + " SELECT fetched_at, ROW_NUMBER() OVER (PARTITION BY report_date"
            + " ORDER BY " + FIN_ORDER + ") AS rn"
            + " FROM read_parquet(?, hive_partitioning=true) WHERE code = ?) q"
            + " WHERE rn = 1";
        try (var lease = leaseConnection(); var ps = prepare(lease.connection, sql,
                parquetGlob("fin_data_versions"), code);
             var rs = ps.executeQuery()) {
            if (!rs.next()) return Optional.empty();
            Object raw = rs.getObject(1);
            return com.jujin.harness.market.DataUtils.toInstant(raw);
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB latestFetchedAt 失败: " + e.getMessage(), e);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 剩余读取：因子覆盖校验 / 复权起点 / 覆盖边界 / 成交额映射 / 指数计数
    // ═══════════════════════════════════════════════════════════════

    public KLineStore.CoverageBounds coverageBounds(
            String code, Market market, KLineStore.Period period) {
        String ds = klineDataset(period);
        if (!hasDataset(ds)) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT MIN(trade_date), MAX(trade_date) FROM read_parquet(?, hive_partitioning=true) "
                    + "WHERE market = ? AND code = ?", parquetGlob(ds), market.name(), code);
             var rs = ps.executeQuery()) {
            if (!rs.next()) return new KLineStore.CoverageBounds(
                Optional.empty(), Optional.empty());
            return new KLineStore.CoverageBounds(
                Optional.ofNullable(date(rs, 1)), Optional.ofNullable(date(rs, 2)));
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB coverageBounds 失败: " + e.getMessage(), e);
        }
    }

    public Optional<LocalDate> factorCoverageStart() {
        if (!hasDataset("factor_daily")) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT MIN(trade_date) FROM read_parquet(?, hive_partitioning=true) "
                    + "WHERE factor > 0", parquetGlob("factor_daily"));
             var rs = ps.executeQuery()) {
            return Optional.ofNullable(rs.next() ? date(rs, 1) : null);
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB factorCoverageStart 失败: " + e.getMessage(), e);
        }
    }

    public com.jujin.harness.market.service.FactorCoverage factorCoverage(
            LocalDate start, int lookbackDays) {
        if (start == null || !hasDataset("kline_daily") || !hasDataset("factor_daily")) return null;
        LocalDate required = start.minusDays(Math.max(1, lookbackDays));
        try {
            var factorFirst = new HashMap<String, LocalDate>();
            try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                    "SELECT code, MIN(trade_date) FROM read_parquet(?, hive_partitioning=true) "
                        + "WHERE market = 'CN' AND factor > 0 AND trade_date <= CAST(? AS DATE) "
                        + "AND year <= " + required.getYear() + " GROUP BY code",
                    parquetGlob("factor_daily"), required.toString());
                 var rs = ps.executeQuery()) {
                while (rs.next()) factorFirst.put(str(rs, 1), date(rs, 2));
            }
            var factorWindowFirst = new HashMap<String, LocalDate>();
            var factorDays = new HashMap<String, Long>();
            try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                    "SELECT code, MIN(trade_date), COUNT(*) FROM read_parquet(?, hive_partitioning=true) "
                        + "WHERE market = 'CN' AND factor > 0 "
                        + "AND trade_date BETWEEN CAST(? AS DATE) AND CAST(? AS DATE) "
                        + "AND year BETWEEN " + required.getYear() + " AND " + start.getYear()
                        + " GROUP BY code",
                    parquetGlob("factor_daily"), required.toString(), start.toString());
                 var rs = ps.executeQuery()) {
                while (rs.next()) {
                    factorWindowFirst.put(str(rs, 1), date(rs, 2));
                    factorDays.put(str(rs, 1), lng(rs, 3));
                }
            }
            int expected = 0, covered = 0;
            var missing = new ArrayList<String>();
            try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                    "SELECT code, MIN(trade_date), MAX(trade_date), COUNT(*) "
                        + "FROM read_parquet(?, hive_partitioning=true) "
                        + "WHERE market = 'CN' "
                        + "AND trade_date BETWEEN CAST(? AS DATE) AND CAST(? AS DATE) "
                        + "AND year BETWEEN " + required.getYear() + " AND " + start.getYear()
                        + " GROUP BY code",
                    parquetGlob("kline_daily"), required.toString(), start.toString());
                 var rs = ps.executeQuery()) {
                while (rs.next()) {
                    String code = str(rs, 1);
                    LocalDate firstK = date(rs, 2);
                    LocalDate lastK = date(rs, 3);
                    long kDays = lng(rs, 4);
                    if (firstK == null || lastK == null || firstK.isAfter(start)
                            || lastK.isBefore(start.minusDays(7))) continue;
                    expected++;
                    LocalDate firstF = factorFirst.get(code);
                    long fDays = factorDays.getOrDefault(code, 0L);
                    LocalDate effectiveRequired = firstK.isAfter(required) ? firstK : required;
                    if (firstF == null) firstF = factorWindowFirst.get(code);
                    boolean coveredRow = firstF != null && !firstF.isAfter(effectiveRequired)
                        && fDays >= kDays;
                    if (coveredRow) {
                        covered++;
                    } else if (missing.size() < 20) {
                        missing.add(code);
                    }
                }
            }
            return com.jujin.harness.market.service.FactorCoverage.of(expected, covered, missing);
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB factorCoverage 失败: " + e.getMessage(), e);
        }
    }

    public Map<LocalDate, BigDecimal> amountMap(String code, Market market,
                                                              KLineStore.Period period) {
        String ds = klineDataset(period);
        if (!hasDataset(ds)) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT trade_date, amount FROM read_parquet(?, hive_partitioning=true) "
                    + "WHERE market = ? AND code = ?", parquetGlob(ds), market.name(), code);
             var rs = ps.executeQuery()) {
            var out = new LinkedHashMap<LocalDate, BigDecimal>();
            while (rs.next()) {
                LocalDate d = date(rs, 1);
                BigDecimal a = dec(rs, 2);
                if (d != null && a != null) out.put(d, a);
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB amountMap 失败: " + e.getMessage(), e);
        }
    }

    public Integer countFactors(String code, Market market) {
        if (!hasDataset("factor_daily")) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT COUNT(*) FROM read_parquet(?, hive_partitioning=true) "
                    + "WHERE market = ? AND code = ?", parquetGlob("factor_daily"),
                market.name(), code);
             var rs = ps.executeQuery()) {
            return rs.next() ? (int) lng(rs, 1) : 0;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB countFactors 失败: " + e.getMessage(), e);
        }
    }

    public Integer countIndex(String code) {
        if (!hasDataset("kline_index")) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT COUNT(*) FROM read_parquet(?, hive_partitioning=true) WHERE code = ?",
                parquetGlob("kline_index"), code);
             var rs = ps.executeQuery()) {
            return rs.next() ? (int) lng(rs, 1) : 0;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB countIndex 失败: " + e.getMessage(), e);
        }
    }

    public FundamentalsStore.ReplayCoverage replayCoverage(String code) {
        if (!hasDataset("fin_data_versions")) return null;
        String sql = "SELECT MIN(COALESCE(observed_date, visible_date, report_date)), "
            + "MAX(COALESCE(observed_date, visible_date, report_date)), COUNT(*), "
            + "COUNT(DISTINCT code), COUNT(DISTINCT report_date), "
            + "SUM(CASE WHEN revision_id = 'legacy' THEN 1 ELSE 0 END) "
            + "FROM read_parquet(?, hive_partitioning=true)"
            + (code == null ? "" : " WHERE code = ?");
        try (var lease = leaseConnection();
             var ps = code == null
                ? prepare(lease.connection, sql, parquetGlob("fin_data_versions"))
                : prepare(lease.connection, sql, parquetGlob("fin_data_versions"), code);
             var rs = ps.executeQuery()) {
            if (!rs.next()) return FundamentalsStore.ReplayCoverage.EMPTY;
            return new FundamentalsStore.ReplayCoverage(
                date(rs, 1), date(rs, 2), lng(rs, 3), lng(rs, 4), lng(rs, 5), lng(rs, 6));
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB replayCoverage 失败: " + e.getMessage(), e);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 宏观序列 / 研报元数据（macro_series / research_reports Parquet）
    // ═══════════════════════════════════════════════════════════════

    /** 宏观序列最近 N 期（新→旧）；数据集不可用返回 null。 */
    public List<MacroStore.Item> macroSeries(String series, int limit) {
        if (!hasDataset("macro_series")) return null;
        String sql = "SELECT series, period, value, yoy, mom, unit, source "
            + "FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE series = ? ORDER BY period DESC LIMIT ?";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("macro_series"),
                 series, Math.max(1, Math.min(120, limit)));
             var rs = ps.executeQuery()) {
            var out = new ArrayList<MacroStore.Item>();
            while (rs.next()) {
                out.add(new MacroStore.Item(str(rs, 1), str(rs, 2),
                    nullableDbl(rs, 3), nullableDbl(rs, 4), nullableDbl(rs, 5),
                    str(rs, 6), str(rs, 7)));
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB macroSeries 失败: " + e.getMessage(), e);
        }
    }

    /** 研报元数据（按代码 + 发布日期/机构过滤，新→旧）；数据集不可用返回 null。 */
    public List<ResearchReportStore.Item> researchReports(String code, LocalDate from,
                                                          String org, int limit) {
        if (!hasDataset("research_reports")) return null;
        String sql = "SELECT info_code, code, title, org, analysts, rating, rating_change,"
            + " publish_date, industry, eps_this, pe_this, eps_next, pe_next, pdf_url"
            + " FROM read_parquet(?, hive_partitioning=true)"
            + " WHERE code = ? AND publish_date >= CAST(? AS DATE)";
        var args = new ArrayList<Object>();
        args.add(parquetGlob("research_reports"));
        args.add(code);
        args.add(from.toString());
        if (org != null && !org.isBlank()) {
            sql += " AND (org ILIKE ? OR org = ?)";
            args.add("%" + org.strip() + "%");
            args.add(org.strip());
        }
        sql += " ORDER BY publish_date DESC LIMIT ?";
        args.add(Math.max(1, Math.min(100, limit)));
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, args.toArray());
             var rs = ps.executeQuery()) {
            var out = new ArrayList<ResearchReportStore.Item>();
            while (rs.next()) {
                out.add(new ResearchReportStore.Item(str(rs, 1), str(rs, 2),
                    str(rs, 3) == null ? "" : str(rs, 3), str(rs, 4), str(rs, 5),
                    str(rs, 6), str(rs, 7), date(rs, 8), str(rs, 9),
                    nullableDbl(rs, 10), nullableDbl(rs, 11), nullableDbl(rs, 12),
                    nullableDbl(rs, 13), str(rs, 14)));
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB researchReports 失败: " + e.getMessage(), e);
        }
    }

    private static Double nullableDbl(ResultSet rs, int idx) throws Exception {
        BigDecimal v = dec(rs, idx);
        return v == null ? null : v.doubleValue();
    }

    // ═══════════════════════════════════════════════════════════════
    // 股票主数据（stock_master Parquet，一次性全量装载）
    // ═══════════════════════════════════════════════════════════════

    public record StockMasterEntry(String code, String name, String market,
                                   String exchange, String board, String area) {}

    /** 全量股票主数据（按 code 升序）；数据集不可用返回 null。 */
    public List<StockMasterEntry> stockMasterAll() {
        if (!hasDataset("stock_master")) return null;
        String sql = "SELECT code, name, market, exchange, board, area "
            + "FROM read_parquet(?, hive_partitioning=true) ORDER BY code";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("stock_master"));
             var rs = ps.executeQuery()) {
            var out = new ArrayList<StockMasterEntry>();
            while (rs.next()) {
                out.add(new StockMasterEntry(str(rs, 1), str(rs, 2), str(rs, 3),
                    str(rs, 4), str(rs, 5), str(rs, 6)));
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB stockMasterAll 失败: " + e.getMessage(), e);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 复权事件 / 行业分类（corporate_events / stock_enrichment /
    // stock_industry_history Parquet）
    // ═══════════════════════════════════════════════════════════════

    /** 单股除权除息事件（ex_date 升序）；数据集不可用返回 null。 */
    public List<CorporateEventStore.CorporateEvent> corporateEvents(String code, Market market) {
        if (!hasDataset("corporate_events")) return null;
        String sql = "SELECT ex_date, dividend_per_share, per_share_bonus, allotment_ratio,"
            + " allotment_price, source FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE market = ? AND code = ? ORDER BY ex_date";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("corporate_events"),
                 market.name(), code);
             var rs = ps.executeQuery()) {
            var out = new ArrayList<CorporateEventStore.CorporateEvent>();
            while (rs.next()) {
                out.add(new CorporateEventStore.CorporateEvent(date(rs, 1),
                    dec(rs, 2), dec(rs, 3), dec(rs, 4), dec(rs, 5), str(rs, 6)));
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB corporateEvents 失败: " + e.getMessage(), e);
        }
    }

    /** 单股事件数；数据集不可用返回 null。 */
    public Integer countCorporateEvents(String code, Market market) {
        if (!hasDataset("corporate_events")) return null;
        String sql = "SELECT COUNT(*) FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE market = ? AND code = ?";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("corporate_events"),
                 market.name(), code);
             var rs = ps.executeQuery()) {
            return rs.next() ? (int) lng(rs, 1) : 0;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB countCorporateEvents 失败: " + e.getMessage(), e);
        }
    }

    /** 单股当前富化快照；数据集不可用返回 null。 */
    public Optional<StockEnrichmentStore.Entry> enrichment(String code, Market market) {
        if (!hasDataset("stock_enrichment")) return null;
        String sql = "SELECT code, industry, concept_tags, enriched_at "
            + "FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE market = ? AND code = ? LIMIT 1";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("stock_enrichment"),
                 market.name(), code);
             var rs = ps.executeQuery()) {
            return rs.next() ? Optional.of(enrichmentEntry(rs)) : Optional.empty();
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB enrichment 失败: " + e.getMessage(), e);
        }
    }

    /** 某市场全部当前富化快照（按 code 升序）；数据集不可用返回 null。 */
    public Map<String, StockEnrichmentStore.Entry> enrichmentAll(Market market) {
        if (!hasDataset("stock_enrichment")) return null;
        String sql = "SELECT code, industry, concept_tags, enriched_at "
            + "FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE market = ? ORDER BY code";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("stock_enrichment"),
                 market.name());
             var rs = ps.executeQuery()) {
            var out = new LinkedHashMap<String, StockEnrichmentStore.Entry>();
            while (rs.next()) {
                var e = enrichmentEntry(rs);
                if (e.code() != null) out.put(e.code(), e);
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB enrichmentAll 失败: " + e.getMessage(), e);
        }
    }

    /** 某市场富化快照条数；数据集不可用返回 null。 */
    public Integer countEnrichment(Market market) {
        if (!hasDataset("stock_enrichment")) return null;
        String sql = "SELECT COUNT(*) FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE market = ?";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("stock_enrichment"),
                 market.name());
             var rs = ps.executeQuery()) {
            return rs.next() ? (int) lng(rs, 1) : 0;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB countEnrichment 失败: " + e.getMessage(), e);
        }
    }

    /** 某 code 在 asOf 当日生效的行业；数据集不可用返回 null。 */
    public Optional<String> industryAt(String code, LocalDate asOf) {
        if (!hasDataset("stock_industry_history")) return null;
        String sql = "SELECT industry FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE market = ? AND code = ? AND effective_date <= CAST(? AS DATE) "
            + "AND year <= ? ORDER BY effective_date DESC LIMIT 1";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("stock_industry_history"),
                 Market.CN.name(), code, asOf.toString(), asOf.getYear());
             var rs = ps.executeQuery()) {
            if (!rs.next()) return Optional.empty();
            String ind = str(rs, 1);
            return ind == null || ind.isBlank() ? Optional.empty() : Optional.of(ind);
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB industryAt 失败: " + e.getMessage(), e);
        }
    }

    /** 某日全市场行业快照（每只股票取 ≤asOf 最近生效行）；数据集不可用返回 null。 */
    public Map<String, String> industrySnapshotAt(LocalDate asOf) {
        if (asOf == null || !hasDataset("stock_industry_history")) return null;
        String sql = "WITH h AS ("
            + " SELECT code, industry, effective_date"
            + " FROM read_parquet(?, hive_partitioning=true)"
            + " WHERE market = ? AND effective_date <= CAST(? AS DATE) AND year <= ?"
            + ") SELECT code, arg_max(industry, effective_date) AS industry"
            + " FROM h GROUP BY code ORDER BY code";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("stock_industry_history"),
                 Market.CN.name(), asOf.toString(), asOf.getYear());
             var rs = ps.executeQuery()) {
            var out = new LinkedHashMap<String, String>();
            while (rs.next()) {
                String code = str(rs, 1);
                String ind = str(rs, 2);
                if (code != null && ind != null && !ind.isBlank()) out.put(code, ind);
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB industrySnapshotAt 失败: " + e.getMessage(), e);
        }
    }

    /** 全市场概念标签历史（按 code 分组、生效日升序）；数据集不可用返回 null。 */
    public Map<String, List<IndustryHistoryStore.ConceptVersion>> industryConceptHistory(Market market) {
        if (!hasDataset("stock_industry_history")) return null;
        String sql = "SELECT code, effective_date, concept_tags "
            + "FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE market = ? AND concept_tags IS NOT NULL "
            + "ORDER BY code, effective_date";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("stock_industry_history"),
                 market.name());
             var rs = ps.executeQuery()) {
            var out = new LinkedHashMap<String, List<IndustryHistoryStore.ConceptVersion>>();
            while (rs.next()) {
                String code = str(rs, 1);
                LocalDate d = date(rs, 2);
                if (code == null || d == null) continue;
                out.computeIfAbsent(code, k -> new ArrayList<>())
                    .add(new IndustryHistoryStore.ConceptVersion(d, parseTags(str(rs, 3))));
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB industryConceptHistory 失败: " + e.getMessage(), e);
        }
    }

    /** 分类历史指纹材料（与 SQLite 路径同格式）；数据集不可用返回 null。 */
    public String industryFingerprintMaterial(Market market) {
        if (!hasDataset("stock_industry_history")) return null;
        String sql = "SELECT code, effective_date, industry, concept_tags "
            + "FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE market = ? ORDER BY code, effective_date";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("stock_industry_history"),
                 market.name());
             var rs = ps.executeQuery()) {
            var sb = new StringBuilder();
            while (rs.next()) {
                sb.append(str(rs, 1)).append('|')
                    .append(date(rs, 2)).append('|')
                    .append(str(rs, 3)).append('|')
                    .append(str(rs, 4)).append('\n');
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB industryFingerprintMaterial 失败: " + e.getMessage(), e);
        }
    }

    /** 分类历史覆盖（最早/最晚生效日、记录数、代码数）；数据集不可用返回 null。 */
    public Map<String, Object> industryCoverage() {
        if (!hasDataset("stock_industry_history")) return null;
        String sql = "SELECT MIN(effective_date), MAX(effective_date), COUNT(*),"
            + " COUNT(DISTINCT code) FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE market = ?";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("stock_industry_history"),
                 Market.CN.name());
             var rs = ps.executeQuery()) {
            var out = new LinkedHashMap<String, Object>();
            if (rs.next()) {
                LocalDate a = date(rs, 1), b = date(rs, 2);
                out.put("replayFrom", a == null ? null : a.toString());
                out.put("replayTo", b == null ? null : b.toString());
                out.put("records", lng(rs, 3));
                out.put("codes", lng(rs, 4));
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB industryCoverage 失败: " + e.getMessage(), e);
        }
    }

    private static StockEnrichmentStore.Entry enrichmentEntry(ResultSet rs) throws Exception {
        return new StockEnrichmentStore.Entry(str(rs, 1), str(rs, 2),
            parseTags(str(rs, 3)),
            com.jujin.harness.market.DataUtils.toInstant(rs.getObject(4)).orElse(null));
    }

    private static List<String> parseTags(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            var arr = JsonUtils.parseArray(json);
            if (arr == null) return List.of();
            var tags = new ArrayList<String>();
            for (int i = 0; i < arr.size(); i++) {
                String t = arr.getString(i);
                if (t != null) tags.add(t);
            }
            return List.copyOf(tags);
        } catch (Exception e) {
            return List.of();
        }
    }

    /** 某代码某日分钟线（按时间升序）；数据集不可用返回 null。 */
    public List<MinuteBar> minuteBars(String code, MinutePeriod period, LocalDate date) {
        if (!hasDataset("minute_bars")) return null;
        String sql = "SELECT time, open, high, low, close, volume, turnover_pct "
            + "FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE period = ? AND code = ? AND trade_date = CAST(? AS DATE) AND year = ? "
            + "ORDER BY time";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("minute_bars"),
                 period.key(), code, date.toString(), date.getYear());
             var rs = ps.executeQuery()) {
            var out = new ArrayList<MinuteBar>();
            while (rs.next()) {
                String t = str(rs, 1);
                if (t == null || t.length() < 5) continue;
                try {
                    out.add(new MinuteBar(date, java.time.LocalTime.parse(t.substring(0, 5)),
                        dec(rs, 2), dec(rs, 3), dec(rs, 4), dec(rs, 5),
                        lng(rs, 6), dbl(rs, 7)));
                } catch (Exception ignored) {
                    // 非法时间行跳过
                }
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB minuteBars 失败: " + e.getMessage(), e);
        }
    }

    /** 某代码某周期已落盘分钟线交易日（升序）；数据集不可用返回 null。 */
    public List<LocalDate> minuteDates(String code, MinutePeriod period) {
        if (!hasDataset("minute_bars")) return null;
        String sql = "SELECT DISTINCT trade_date FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE period = ? AND code = ? ORDER BY trade_date";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("minute_bars"),
                 period.key(), code);
             var rs = ps.executeQuery()) {
            var out = new ArrayList<LocalDate>();
            while (rs.next()) {
                LocalDate d = date(rs, 1);
                if (d != null) out.add(d);
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB minuteDates 失败: " + e.getMessage(), e);
        }
    }

    /** 自定义因子面板单日 code → score；数据集不可用返回 null，无日期返回空 Map。 */
    public Map<String, Double> customFactorPanelRows(String panelKey, LocalDate date) {
        if (!hasDataset("custom_factor_panel")) return null;
        String sql = "SELECT code, score FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE panel_key = ? AND trade_date = CAST(? AS DATE) AND year = ?";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("custom_factor_panel"),
                 panelKey, date.toString(), date.getYear());
             var rs = ps.executeQuery()) {
            var out = new LinkedHashMap<String, Double>();
            while (rs.next()) {
                String code = str(rs, 1);
                BigDecimal v = dec(rs, 2);
                if (code != null && v != null) out.put(code, v.doubleValue());
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB customFactorPanelRows 失败: " + e.getMessage(), e);
        }
    }

    /** 自定义因子面板单日是否存在；数据集不可用返回 null。 */
    public Boolean customFactorPanelExists(String panelKey, LocalDate date) {
        if (!hasDataset("custom_factor_panel")) return null;
        String sql = "SELECT 1 FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE panel_key = ? AND trade_date = CAST(? AS DATE) AND year = ? LIMIT 1";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("custom_factor_panel"),
                 panelKey, date.toString(), date.getYear());
             var rs = ps.executeQuery()) {
            return rs.next();
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB customFactorPanelExists 失败: " + e.getMessage(), e);
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 因子面板 / 评分缓存（输出型 Parquet 数据集）
    // ═══════════════════════════════════════════════════════════════

    /** 因子面板单行（market 层中性结构；strategy 层转换为 FactorPanel.Row）。 */
    public record PanelRow(String code, Map<String, Double> factors, boolean liquid,
                           boolean st, boolean bse, boolean valueGatePass,
                           boolean momentumGatePass, boolean hasStockChg20,
                           double stockChg20, LocalDate stockChg20Start,
                           String growthReason) {}

    /** 单日因子面板是否存在；数据集不可用返回 null。 */
    public Boolean factorPanelExists(String panelVersion, int lagDays, String revision,
                                     LocalDate asOf) {
        if (!hasDataset("factor_panel")) return null;
        String sql = "SELECT 1 FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE panel_version = ? AND lag = ? AND revision = ? "
            + "AND trade_date = CAST(? AS DATE) AND year = ? LIMIT 1";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("factor_panel"),
                 panelVersion, "lag" + lagDays, revision, asOf.toString(), asOf.getYear());
             var rs = ps.executeQuery()) {
            return rs.next();
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB factorPanelExists 失败: " + e.getMessage(), e);
        }
    }

    /** 单日因子面板行；数据集不可用返回 null，空面板返回空列表。 */
    public List<PanelRow> factorPanelRows(String panelVersion, int lagDays, String revision,
                                          LocalDate asOf) {
        if (!hasDataset("factor_panel")) return null;
        String sql = "SELECT code, lq, st, bse, vg, mg, m20v, m20, m20s, growthReason, factors "
            + "FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE panel_version = ? AND lag = ? AND revision = ? "
            + "AND trade_date = CAST(? AS DATE) AND year = ?";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("factor_panel"),
                 panelVersion, "lag" + lagDays, revision, asOf.toString(), asOf.getYear());
             var rs = ps.executeQuery()) {
            var out = new ArrayList<PanelRow>();
            while (rs.next()) {
                String code = str(rs, 1);
                if (code == null || code.isBlank()) continue;
                BigDecimal m20 = dec(rs, 8);
                out.add(new PanelRow(code, structMap(rs.getObject(11)),
                    lng(rs, 2) != 0L, lng(rs, 3) != 0L, lng(rs, 4) != 0L,
                    lng(rs, 5) != 0L, lng(rs, 6) != 0L, lng(rs, 7) != 0L,
                    m20 == null ? 0.0 : m20.doubleValue(), date(rs, 9),
                    str(rs, 10) == null ? "" : str(rs, 10)));
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB factorPanelRows 失败: " + e.getMessage(), e);
        }
    }

    /** 评分缓存单行（market 层中性结构；strategy 层转换为 StockScore）。 */
    public record ScoreCacheEntry(
        String code, String name, String industry,
        double techScore, double fundamentalScore, double sentimentScore, double flowScore,
        double valueScore, double momentumScore, double garpScore, double valuationScore,
        double roadmapStage, double aiguScore, double entryTimingScore,
        Map<String, Double> valuationFactors, Map<String, Double> scoreCoverage,
        Map<String, List<String>> missingFactors,
        Map<String, Map<String, Double>> factorContributions) {}

    /** 单日策略评分缓存；数据集不可用返回 null，无该缓存返回空列表。 */
    public List<ScoreCacheEntry> scoreCacheRows(String strategyId, String cacheVersion,
                                                String profileFp, String cacheVariant,
                                                LocalDate asOf) {
        if (!hasDataset("score_cache")) return null;
        String sql = "SELECT code, name, industry, techScore, fundamentalScore, "
            + "sentimentScore, flowScore, valueScore, momentumScore, garpScore, "
            + "valuationScore, roadmapStage, aiguScore, entryTimingScore, "
            + "valuationFactorsJson, scoreCoverageJson, missingFactorsJson, "
            + "factorContributionsJson FROM read_parquet(?, hive_partitioning=true) "
            + "WHERE strategy_id = ? AND cache_version = ? AND profile_fp = ? "
            + "AND cache_variant = ? AND trade_date = CAST(? AS DATE) AND year = ?";
        try (var lease = leaseConnection();
             var ps = prepare(lease.connection, sql, parquetGlob("score_cache"),
                 strategyId, cacheVersion, profileFp, cacheVariant, asOf.toString(),
                 asOf.getYear());
             var rs = ps.executeQuery()) {
            var out = new ArrayList<ScoreCacheEntry>();
            while (rs.next()) {
                out.add(new ScoreCacheEntry(
                    str(rs, 1), str(rs, 2) == null ? "" : str(rs, 2),
                    str(rs, 3) == null ? "" : str(rs, 3),
                    dbl(rs, 4), dbl(rs, 5), dbl(rs, 6), dbl(rs, 7), dbl(rs, 8),
                    dbl(rs, 9), dbl(rs, 10), dbl(rs, 11), dbl(rs, 12), dbl(rs, 13),
                    dbl(rs, 14),
                    parseDoubleMap(str(rs, 15)), parseDoubleMap(str(rs, 16)),
                    parseStringListMap(str(rs, 17)), parseNestedDoubleMap(str(rs, 18))));
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB scoreCacheRows 失败: " + e.getMessage(), e);
        }
    }

    private static double dbl(ResultSet rs, int idx) throws Exception {
        BigDecimal v = dec(rs, idx);
        return v == null ? 0.0 : v.doubleValue();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Double> structMap(Object raw) {
        if (raw == null) return Map.of();
        Object mapObj = raw;
        if (!(raw instanceof Map)) {
            try {
                var m = raw.getClass().getMethod("getMap");
                mapObj = m.invoke(raw);
            } catch (Exception e) {
                return Map.of();
            }
        }
        if (!(mapObj instanceof Map<?, ?> map)) return Map.of();
        var out = new LinkedHashMap<String, Double>();
        for (var e : map.entrySet()) {
            if (e.getKey() != null && e.getValue() instanceof Number n) {
                out.put(String.valueOf(e.getKey()), n.doubleValue());
            }
        }
        return Map.copyOf(out);
    }

    private static Map<String, Double> parseDoubleMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            var obj = JsonUtils.parseObject(json);
            if (obj == null) return Map.of();
            var out = new LinkedHashMap<String, Double>();
            for (String k : obj.keySet()) {
                Double v = obj.getDouble(k);
                if (v != null) out.put(k, v);
            }
            return Map.copyOf(out);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static Map<String, List<String>> parseStringListMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            var obj = JsonUtils.parseObject(json);
            if (obj == null) return Map.of();
            var out = new LinkedHashMap<String, List<String>>();
            for (String k : obj.keySet()) {
                var arr = obj.getArray(k);
                if (arr == null) continue;
                var vals = new ArrayList<String>();
                for (int i = 0; i < arr.size(); i++) {
                    String v = arr.getString(i);
                    if (v != null) vals.add(v);
                }
                out.put(k, List.copyOf(vals));
            }
            return Map.copyOf(out);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static Map<String, Map<String, Double>> parseNestedDoubleMap(String json) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            var obj = JsonUtils.parseObject(json);
            if (obj == null) return Map.of();
            var out = new LinkedHashMap<String, Map<String, Double>>();
            for (String k : obj.keySet()) {
                var inner = obj.getObject(k);
                if (inner == null) continue;
                var vals = new LinkedHashMap<String, Double>();
                for (String f : inner.keySet()) {
                    Double v = inner.getDouble(f);
                    if (v != null) vals.put(f, v);
                }
                out.put(k, Map.copyOf(vals));
            }
            return Map.copyOf(out);
        } catch (Exception e) {
            return Map.of();
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 宇宙历史快照（universe_history Parquet）
    // ═══════════════════════════════════════════════════════════════

    public Optional<com.jujin.harness.market.store.UniverseHistoryStore.Snapshot>
            universeLatestOnOrBefore(LocalDate date) {
        if (!hasDataset("universe_history")) return null;
        try {
            LocalDate snapshotDate;
            try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                    "SELECT MAX(trade_date) FROM read_parquet(?, hive_partitioning=true) "
                        + "WHERE trade_date <= CAST(? AS DATE) AND year <= " + date.getYear(),
                    parquetGlob("universe_history"), date.toString());
                 var rs = ps.executeQuery()) {
                snapshotDate = rs.next() ? date(rs, 1) : null;
            }
            if (snapshotDate == null) return Optional.empty();
            var names = new LinkedHashMap<String, String>();
            var st = new HashSet<String>();
            try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                    "SELECT code, name, is_st FROM read_parquet(?, hive_partitioning=true) "
                        + "WHERE trade_date = CAST(? AS DATE) AND year = " + snapshotDate.getYear()
                        + " ORDER BY code",
                    parquetGlob("universe_history"), snapshotDate.toString());
                 var rs = ps.executeQuery()) {
                while (rs.next()) {
                    String c = str(rs, 1);
                    if (c == null) continue;
                    names.put(c, str(rs, 2) != null ? str(rs, 2) : "");
                    if (lng(rs, 3) != 0L) st.add(c);
                }
            }
            return Optional.of(new com.jujin.harness.market.store.UniverseHistoryStore.Snapshot(
                snapshotDate, Map.copyOf(names), Set.copyOf(st)));
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB universeLatestOnOrBefore 失败: " + e.getMessage(), e);
        }
    }

    public Optional<LocalDate> universeFirstDate() {
        if (!hasDataset("universe_history")) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT MIN(trade_date) FROM read_parquet(?, hive_partitioning=true)",
                parquetGlob("universe_history"));
             var rs = ps.executeQuery()) {
            return Optional.ofNullable(rs.next() ? date(rs, 1) : null);
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB universeFirstDate 失败: " + e.getMessage(), e);
        }
    }

    public Optional<LocalDate> universeLastDate() {
        if (!hasDataset("universe_history")) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT MAX(trade_date) FROM read_parquet(?, hive_partitioning=true)",
                parquetGlob("universe_history"));
             var rs = ps.executeQuery()) {
            return Optional.ofNullable(rs.next() ? date(rs, 1) : null);
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB universeLastDate 失败: " + e.getMessage(), e);
        }
    }

    public Set<LocalDate> universeDatesBetween(LocalDate start, LocalDate end) {
        if (!hasDataset("universe_history")) return null;
        try (var lease = leaseConnection(); var ps = prepare(lease.connection,
                "SELECT DISTINCT trade_date FROM read_parquet(?, hive_partitioning=true) "
                    + "WHERE trade_date BETWEEN CAST(? AS DATE) AND CAST(? AS DATE) "
                    + "AND year BETWEEN " + start.getYear() + " AND " + end.getYear(),
                parquetGlob("universe_history"), start.toString(), end.toString());
             var rs = ps.executeQuery()) {
            var out = new HashSet<LocalDate>();
            while (rs.next()) {
                LocalDate d = date(rs, 1);
                if (d != null) out.add(d);
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("DuckDB universeDatesBetween 失败: " + e.getMessage(), e);
        }
    }
}
