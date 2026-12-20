package com.jujin.harness.strategy;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 因子面板存储 — 按日一文件（JSONL.gz），路径带公式版本/滞后/数据修订号。
 *
 * <pre>
 * $DATA/outputs/factor-panel/v1/lag90/r20261125-3/2025-01-02.jsonl.gz
 * </pre>
 *
 * <p>设计见 docs/factor-panel-design.md。要点：
 * <ul>
 *   <li>默认开启（{@code -Dfactor.panel.enabled=false} 关闭），关闭时不读写、不建目录</li>
 *   <li>原子写：临时文件 → ATOMIC_MOVE，半成品不冒充完整面板</li>
 *   <li>损坏文件：记 warn、删除、回退冷算；面板失败绝不影响回测</li>
 *   <li>版本/滞后/修订号任一不匹配 → 视为未命中</li>
 * </ul>
 */
public final class FactorPanelStore {

    private static final Logger LOG = LoggerFactory.getLogger(FactorPanelStore.class);

    /** 因子公式/门禁口径版本。任何 FactorEngine 稳定因子变更必须递增。 */
    static final String PANEL_VERSION = "v9";

    private final Path root;
    private final String fixedRevision;
    private final java.util.function.Supplier<String> revisionSupplier;
    private final boolean enabled;

    /** 固定修订号（测试/显式构造）。 */
    public FactorPanelStore(Path root, String revision, boolean enabled) {
        this.root = root;
        this.fixedRevision = sanitize(revision);
        this.revisionSupplier = null;
        this.enabled = enabled;
    }

    private FactorPanelStore(Path root, java.util.function.Supplier<String> revisionSupplier,
                             boolean enabled) {
        this.root = root;
        this.fixedRevision = null;
        this.revisionSupplier = revisionSupplier;
        this.enabled = enabled;
    }

    /** 生产入口：默认开启；关闭用 {@code -Dfactor.panel.enabled=false}。修订号每次操作现读，bump 立即生效。 */
    public static FactorPanelStore fromEnvironment() {
        boolean enabled = Boolean.parseBoolean(
            System.getProperty("factor.panel.enabled", "true"));
        Path root = DataLayout.outputsDir().resolve("factor-panel");
        if (!enabled) return new FactorPanelStore(root, "r0", false);
        return new FactorPanelStore(root,
            () -> com.jujin.harness.kernel.FactorPanelRevision.current(DataLayout.runtimeDir()), true);
    }

    public boolean enabled() { return enabled; }

    /** 当前修订号：生产路径每次现读 revision 文件，回填/导入/手工 invalidate 后无需重启即刻失效。 */
    public String revision() {
        return revisionSupplier != null ? sanitize(revisionSupplier.get()) : fixedRevision;
    }

    public Path root() { return root; }

    /** 分析层 reader（仅当本 store 指向生产 outputs/factor-panel 且 manifest 可用时启用）。 */
    private DuckDbAnalyticsReader analytics() {
        if (!enabled) return null;
        try {
            Path expected = DataLayout.outputsDir().resolve("factor-panel")
                .toAbsolutePath().normalize();
            if (!root.toAbsolutePath().normalize().equals(expected)) return null;
            var r = DuckDbAnalyticsReader.fromEnvironment();
            return r != null && r.manifestReady() ? r : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static FactorPanel.Row toRow(DuckDbAnalyticsReader.PanelRow r) {
        var factors = new EnumMap<Factor, Double>(Factor.class);
        for (var e : r.factors().entrySet()) {
            try {
                if (e.getValue() != null) factors.put(Factor.valueOf(e.getKey()), e.getValue());
            } catch (IllegalArgumentException ignored) {
                // 与 JSONL parseRow 一致：未知因子忽略
            }
        }
        return new FactorPanel.Row(r.code(), Map.copyOf(factors), r.liquid(), r.st(), r.bse(),
            r.valueGatePass(), r.momentumGatePass(), r.hasStockChg20(), r.stockChg20(),
            r.stockChg20Start(), r.growthReason());
    }

    /**
     * 面板清理 — 默认开启后的运维底线：
     * <ol>
     *   <li>删除非当前 {@link #PANEL_VERSION} 的目录（公式升级后的旧版本）</li>
     *   <li>删除当前版本下**非当前修订号**的 lag 目录（回填/导入/手工失效后的旧修订）</li>
     *   <li>{@code maxBytes > 0} 时按日期从旧到新删除当前修订的日文件，直到占用 ≤ 上限</li>
     *   <li>清理超过 1 天的 {@code .tmp-*} 半成品</li>
     * </ol>
     *
     * <p>回测/面板构建/采集运行中直接跳过（不删正在读的文件）。
     * 删除只影响下次该日期的面板构建耗时，不影响回测结果。
     *
     * @param maxBytes 当前修订的总字节上限；{@code <=0} 表示不按大小裁剪
     */
    public Map<String, Object> cleanup(long maxBytes) {
        var out = new LinkedHashMap<String, Object>();
        out.put("enabled", enabled);
        if (!enabled) return out;
        if (com.jujin.harness.kernel.DbActivityGuard.isRunning()
                || com.jujin.harness.kernel.DbActivityGuard.isCollecting()) {
            out.put("skipped", "回测/采集运行中");
            return out;
        }
        String rev = revision();
        long freed = 0;
        int removedFiles = 0;
        int removedDirs = 0;

        // 1) 旧公式版本目录
        if (Files.isDirectory(root)) {
            for (Path p : list(root)) {
                if (!Files.isDirectory(p)) continue;
                if (PANEL_VERSION.equals(p.getFileName().toString())) continue;
                freed += sizeOf(p);
                removedFiles += countFiles(p);
                deleteRecursively(p);
                removedDirs++;
            }
        }

        // 2) 当前版本下的旧修订目录
        Path versionRoot = root.resolve(PANEL_VERSION);
        if (Files.isDirectory(versionRoot)) {
            for (Path lagDir : list(versionRoot)) {
                if (!Files.isDirectory(lagDir)) continue;
                for (Path revDir : list(lagDir)) {
                    if (!Files.isDirectory(revDir)) continue;
                    if (rev.equals(revDir.getFileName().toString())) continue;
                    freed += sizeOf(revDir);
                    removedFiles += countFiles(revDir);
                    deleteRecursively(revDir);
                    removedDirs++;
                }
            }
        }

        // 3) 当前修订按日期裁剪（最旧优先；同一日期跨 lag 一起删）
        long kept = currentRevisionBytes(versionRoot, rev);
        int prunedDates = 0;
        if (maxBytes > 0 && kept > maxBytes) {
            var dates = new java.util.ArrayList<>(
                currentRevisionDates(versionRoot, rev).entrySet());
            dates.sort(Map.Entry.comparingByKey());
            for (var e : dates) {
                if (kept <= maxBytes) break;
                for (Path f : e.getValue()) {
                    long sz = size(f);
                    if (delete(f)) {
                        kept -= sz;
                        freed += sz;
                        removedFiles++;
                    }
                }
                prunedDates++;
                LOG.info("FactorPanel: pruned {} ({} files)", e.getKey(), e.getValue().size());
            }
        }

        // 4) 陈旧临时文件
        removeStaleTemps(root);

        out.put("revision", rev);
        out.put("freedBytes", freed);
        out.put("removedFiles", removedFiles);
        out.put("removedDirs", removedDirs);
        out.put("prunedDates", prunedDates);
        out.put("keptBytes", kept);
        LOG.info("FactorPanel cleanup: rev={} freed={}MB files={} dirs={} prunedDates={} kept={}MB",
            rev, freed / 1_048_576, removedFiles, removedDirs, prunedDates, kept / 1_048_576);
        return out;
    }

    // ── 清理辅助 ──

    private static java.util.List<Path> list(Path dir) {
        try (var s = Files.list(dir)) { return s.toList(); }
        catch (Exception e) { return java.util.List.of(); }
    }

    private static long size(Path f) {
        try { return Files.isRegularFile(f) ? Files.size(f) : 0; }
        catch (Exception e) { return 0; }
    }

    private static long sizeOf(Path dir) {
        long total = 0;
        for (Path p : list(dir)) total += Files.isDirectory(p) ? sizeOf(p) : size(p);
        return total;
    }

    private static int countFiles(Path dir) {
        int n = 0;
        for (Path p : list(dir)) n += Files.isDirectory(p) ? countFiles(p) : 1;
        return n;
    }

    private static void deleteRecursively(Path dir) {
        for (Path p : list(dir)) {
            if (Files.isDirectory(p)) deleteRecursively(p); else delete(p);
        }
        delete(dir);
    }

    private static boolean delete(Path p) {
        try { Files.deleteIfExists(p); return true; }
        catch (Exception e) { return false; }
    }

    private long currentRevisionBytes(Path versionRoot, String rev) {
        long total = 0;
        for (Path lagDir : list(versionRoot)) {
            Path revDir = lagDir.resolve(rev);
            if (Files.isDirectory(revDir)) total += sizeOf(revDir);
        }
        return total;
    }

    /** 当前修订的日期 → 文件列表（同一日期可能有多个 lag 目录）。 */
    private java.util.TreeMap<LocalDate, java.util.List<Path>> currentRevisionDates(
            Path versionRoot, String rev) {
        var byDate = new java.util.TreeMap<LocalDate, java.util.List<Path>>();
        for (Path lagDir : list(versionRoot)) {
            Path revDir = lagDir.resolve(rev);
            if (!Files.isDirectory(revDir)) continue;
            for (Path f : list(revDir)) {
                String name = f.getFileName().toString();
                if (!name.endsWith(".jsonl.gz")) continue;
                try {
                    LocalDate d = LocalDate.parse(name.substring(0, name.length() - ".jsonl.gz".length()));
                    byDate.computeIfAbsent(d, k -> new java.util.ArrayList<>()).add(f);
                } catch (Exception ignored) { /* 非日期文件不参与裁剪 */ }
            }
        }
        return byDate;
    }

    private static void removeStaleTemps(Path root) {
        if (!Files.isDirectory(root)) return;
        long cutoff = System.currentTimeMillis() - 24L * 3600 * 1000;
        for (Path p : list(root)) {
            if (Files.isDirectory(p)) { removeStaleTemps(p); continue; }
            String n = p.getFileName().toString();
            if (!n.contains(".tmp-")) continue;
            try {
                if (Files.getLastModifiedTime(p).toMillis() < cutoff) delete(p);
            } catch (Exception ignored) { /* best effort */ }
        }
    }

    /** 面板文件路径（测试与运维用）。 */
    Path file(LocalDate asOf, int publishLagDays) {
        return file(asOf, publishLagDays, revision());
    }

    Path file(LocalDate asOf, int publishLagDays, String rev) {
        return root.resolve(PANEL_VERSION)
            .resolve("lag" + publishLagDays)
            .resolve(rev)
            .resolve(asOf + ".jsonl.gz");
    }

    /** 当前标定旋钮指纹（value./aigu./collect.）；面板与 gatePass 仅在同标定下可复用。 */
    public static String calibrationFingerprint() {
        return com.jujin.harness.market.CalibrationSettings
            .fingerprint("value.", "aigu.", "collect.");
    }

    /** 读取完成标记；返回 {size, sha256, calibration}（缺失字段为 null）。 */
    private static String[] readMarker(Path marker) throws Exception {
        String size = null, sha = null, cal = null, universe = "";
        for (String line : Files.readAllLines(marker)) {
            if (line.startsWith("size=")) size = line.substring(5);
            else if (line.startsWith("sha256=")) sha = line.substring(7);
            else if (line.startsWith("calibration=")) cal = line.substring("calibration=".length());
            else if (line.startsWith("universe=")) universe = line.substring("universe=".length());
        }
        return new String[]{size, sha, cal, universe};
    }

    /** 轻量命中检查（P1-B：expectedUniverseFp 非空时还要求 marker universe 完全一致）。 */
    public boolean exists(LocalDate asOf, int publishLagDays, String expectedUniverseFp) {
        if (!enabled) return false;
        Path f = file(asOf, publishLagDays);
        Path marker = f.resolveSibling(f.getFileName() + ".ok");
        if (!Files.isRegularFile(marker)) return false;
        String[] m;
        try {
            m = readMarker(marker);
            String cal = m[2];
            String universe = m[3] == null ? "" : m[3];
            if (!calibrationFingerprint().equals(cal)) return false;
            if (expectedUniverseFp != null && !expectedUniverseFp.equals(universe)) return false;
        } catch (Exception ignored) {
            return false;
        }
        var reader = analytics();
        if (reader != null) {
            try {
                var found = reader.factorPanelExists(PANEL_VERSION, publishLagDays, revision(), asOf);
                if (Boolean.TRUE.equals(found)) return true;
            } catch (Exception e) {
                LOG.warn("FactorPanel: 分析层 exists 失败，回退 JSONL.gz {}: {}", f, e.getMessage());
            }
        }
        if (!Files.isRegularFile(f)) return false;
        try {
            long size = m[0] == null ? -1 : Long.parseLong(m[0]);
            String sha = m[1];
            return size >= 0 && size == Files.size(f)
                && sha != null && sha.equals(sha256(f));
        } catch (Exception ignored) { }
        return false;
    }

    /** P1-B：expectedUniverseFp 非空时还要求 marker universe 一致，否则 miss 让调用方重建。 */
    public Optional<FactorPanel> load(LocalDate asOf, int publishLagDays,
                                      String expectedUniverseFp) {
        if (!enabled) return Optional.empty();
        String rev = revision();
        Path f = file(asOf, publishLagDays, rev);
        Path marker = f.resolveSibling(f.getFileName() + ".ok");
        if (!Files.isRegularFile(marker)) return Optional.empty();
        String markerUniverse = "";
        String[] markerMeta;
        try {
            markerMeta = readMarker(marker);
            // 标定旋钮变化（valuationMin/classOn 等）→ 面板 gatePass 不可跨旋钮复用，视为未命中
            if (!calibrationFingerprint().equals(markerMeta[2])) return Optional.empty();
            markerUniverse = markerMeta[3] == null ? "" : markerMeta[3];
            if (expectedUniverseFp != null && !expectedUniverseFp.equals(markerUniverse)) {
                return Optional.empty();
            }
        } catch (Exception e) {
            return Optional.empty();
        }

        // 优先读分析层 factor_panel Parquet（输出数据集 auto 新鲜度由 reader 按 outputs 清单校验）
        var reader = analytics();
        if (reader != null) {
            try {
                var pqRows = reader.factorPanelRows(PANEL_VERSION, publishLagDays, rev, asOf);
                if (pqRows != null && !pqRows.isEmpty()) {
                    var map = new LinkedHashMap<String, FactorPanel.Row>();
                    for (var pr : pqRows) map.put(pr.code(), toRow(pr));
                    if (!map.isEmpty()) {
                        return Optional.of(new FactorPanel(PANEL_VERSION, publishLagDays, asOf,
                            rev, map, markerUniverse));
                    }
                }
            } catch (Exception e) {
                LOG.warn("FactorPanel: 分析层读取失败，回退 JSONL.gz {}: {}", f, e.getMessage());
            }
        }

        if (!Files.isRegularFile(f)) return Optional.empty();
        try {
            long size = markerMeta[0] == null ? -1 : Long.parseLong(markerMeta[0]);
            String sha = markerMeta[1];
            long actualSize = Files.size(f);
            if (size < 0 || size != actualSize || sha == null || !sha.equals(sha256(f))) {
                try { Files.deleteIfExists(f); } catch (Exception ignored) { }
                try { Files.deleteIfExists(marker); } catch (Exception ignored) { }
                return Optional.empty();
            }
        } catch (Exception e) {
            return Optional.empty();
        }

        var rows = new LinkedHashMap<String, FactorPanel.Row>();
        try (var in = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(Files.newInputStream(f)), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isBlank()) continue;
                var row = parseRow(line);
                if (row != null) rows.put(row.code(), row);
            }
        } catch (Exception e) {
            LOG.warn("FactorPanel: 读取失败，删除并回退冷算 {}: {}", f, e.getMessage());
            try { Files.deleteIfExists(f); } catch (Exception ignored) { /* best effort */ }
            try { Files.deleteIfExists(f.resolveSibling(f.getFileName() + ".ok")); } catch (Exception ignored) { }
            return Optional.empty();
        }
        if (rows.isEmpty()) {
            LOG.warn("FactorPanel: 空面板，删除并回退冷算 {}", f);
            try { Files.deleteIfExists(f); } catch (Exception ignored) { /* best effort */ }
            try { Files.deleteIfExists(f.resolveSibling(f.getFileName() + ".ok")); } catch (Exception ignored) { }
            return Optional.empty();
        }
        return Optional.of(new FactorPanel(PANEL_VERSION, publishLagDays, asOf, rev, rows,
            markerUniverse));
    }

    public boolean save(FactorPanel panel) {
        if (!enabled || panel == null || panel.rows().isEmpty()) return false;
        if (!PANEL_VERSION.equals(panel.version())) {
            LOG.warn("FactorPanel: 版本不一致（panel={}, store={}），拒绝写入",
                panel.version(), PANEL_VERSION);
            return false;
        }
        String rev = revision();
        if (!rev.equals(panel.dataRevision())) {
            LOG.warn("FactorPanel: 修订号不一致（panel={}, store={}），拒绝写入",
                panel.dataRevision(), rev);
            return false;
        }
        Path f = file(panel.asOf(), panel.publishLagDays(), rev);
        String calFp = calibrationFingerprint();
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp-" + ProcessHandle.current().pid()
            + "-" + System.nanoTime());
        try {
            Files.createDirectories(f.getParent());
            try (var out = new BufferedWriter(new OutputStreamWriter(
                    new GZIPOutputStream(Files.newOutputStream(tmp)), StandardCharsets.UTF_8))) {
                for (var row : panel.rows().values()) {
                    out.write(toJson(row));
                    out.newLine();
                }
            }
            try {
                Files.move(tmp, f, StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
            }
            // 完成标记：ensurePanels 命中时只读它，不再解压整份面板。
            com.jujin.harness.kernel.AtomicWrite.write(
                f.resolveSibling(f.getFileName() + ".ok"),
                "size=" + Files.size(f) + "\nrows=" + panel.rows().size()
                    + "\nsha256=" + sha256(f) + "\ncalibration="
                    + calFp + "\nuniverse="
                    + (panel.universeFingerprint() == null ? "" : panel.universeFingerprint())
                    + "\n");
            LOG.info("FactorPanel: saved {} rows → {}", panel.rows().size(), f);
            return true;
        } catch (Exception e) {
            LOG.warn("FactorPanel: 写入失败（不影响回测）{}: {}", f, e.getMessage());
            try { Files.deleteIfExists(tmp); } catch (Exception ignored) { /* best effort */ }
            return false;
        }
    }

    // ── 序列化 ──

    private static String sha256(Path file) throws Exception {
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        try (var in = Files.newInputStream(file)) {
            var buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) digest.update(buf, 0, n);
        }
        var sb = new StringBuilder();
        for (byte b : digest.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static String toJson(FactorPanel.Row row) {
        var o = JsonUtils.object();
        o.put("c", row.code());
        var fj = JsonUtils.object();
        for (var e : row.factors().entrySet()) {
            fj.put(e.getKey().name(), e.getValue());
        }
        o.put("f", fj);
        o.put("lq", row.liquid());
        o.put("st", row.st());
        o.put("bse", row.bse());
        o.put("vg", row.valueGatePass());
        o.put("mg", row.momentumGatePass());
        o.put("m20v", row.hasStockChg20());
        o.put("m20", row.stockChg20());
        if (row.stockChg20Start() != null) o.put("m20s", row.stockChg20Start().toString());
        if (!row.growthReason().isBlank()) o.put("growthReason", row.growthReason());
        return JsonUtils.toJson(o);
    }

    private static FactorPanel.Row parseRow(String line) {
        try {
            var o = JsonUtils.parseObject(line);
            String code = o.getString("c");
            if (code == null || code.isBlank()) return null;
            var f = new EnumMap<Factor, Double>(Factor.class);
            var fj = o.getObject("f");
            if (fj != null) {
                for (String name : fj.keySet()) {
                    try {
                        Double v = fj.getDouble(name);
                        if (v != null) f.put(Factor.valueOf(name), v);
                    } catch (IllegalArgumentException unknownFactor) {
                        // 旧面板里的未知因子：忽略，等版本升级重建
                    }
                }
            }
            return new FactorPanel.Row(code, Map.copyOf(f),
                bool(o.getBoolean("lq")),
                bool(o.getBoolean("st")),
                bool(o.getBoolean("bse")),
                bool(o.getBoolean("vg")),
                bool(o.getBoolean("mg")),
                bool(o.getBoolean("m20v")),
                dbl(o.getDouble("m20")),
                o.getString("m20s") != null ? LocalDate.parse(o.getString("m20s")) : null,
                o.getString("growthReason") != null ? o.getString("growthReason") : "");
        } catch (Exception e) {
            LOG.warn("FactorPanel: 跳过坏行: {}", e.getMessage());
            return null;
        }
    }

    private static boolean bool(Boolean b) { return Boolean.TRUE.equals(b); }
    private static double dbl(Double d) { return d != null ? d : 0; }

    private static String sanitize(String s) {
        if (s == null || s.isBlank()) return "r0";
        String v = s.strip().replaceAll("[^A-Za-z0-9._-]", "_");
        return v.length() > 64 ? v.substring(0, 64) : v;
    }
}
