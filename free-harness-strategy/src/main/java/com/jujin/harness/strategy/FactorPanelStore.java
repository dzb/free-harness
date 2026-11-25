package com.jujin.harness.strategy;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.kernel.DataLayout;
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
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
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
    static final String PANEL_VERSION = "v1";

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

    /** 面板文件路径（测试与运维用）。 */
    Path file(LocalDate asOf, int publishLagDays) {
        return root.resolve(PANEL_VERSION)
            .resolve("lag" + publishLagDays)
            .resolve(revision())
            .resolve(asOf + ".jsonl.gz");
    }

    public Optional<FactorPanel> load(LocalDate asOf, int publishLagDays) {
        if (!enabled) return Optional.empty();
        Path f = file(asOf, publishLagDays);
        if (!Files.isRegularFile(f)) return Optional.empty();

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
            return Optional.empty();
        }
        if (rows.isEmpty()) {
            LOG.warn("FactorPanel: 空面板，删除并回退冷算 {}", f);
            try { Files.deleteIfExists(f); } catch (Exception ignored) { /* best effort */ }
            return Optional.empty();
        }
        return Optional.of(new FactorPanel(PANEL_VERSION, publishLagDays, asOf, revision(), rows));
    }

    public void save(FactorPanel panel) {
        if (!enabled || panel == null || panel.rows().isEmpty()) return;
        if (!PANEL_VERSION.equals(panel.version())) {
            LOG.warn("FactorPanel: 版本不一致（panel={}, store={}），拒绝写入",
                panel.version(), PANEL_VERSION);
            return;
        }
        Path f = file(panel.asOf(), panel.publishLagDays());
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
            LOG.info("FactorPanel: saved {} rows → {}", panel.rows().size(), f);
        } catch (Exception e) {
            LOG.warn("FactorPanel: 写入失败（不影响回测）{}: {}", f, e.getMessage());
            try { Files.deleteIfExists(tmp); } catch (Exception ignored) { /* best effort */ }
        }
    }

    // ── 序列化 ──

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
                dbl(o.getDouble("m20")));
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
