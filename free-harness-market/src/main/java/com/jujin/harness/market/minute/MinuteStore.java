package com.jujin.harness.market.minute;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.harness.market.TickerNormalizer;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 分钟线文件存储 — 按「代码 / 周期 / 交易日」一文件（JSONL.gz）。
 *
 * <pre>
 * $DATA/store/minute/m5/600519/2026-11-25.jsonl.gz
 * </pre>
 *
 * <p>为什么用文件而不是 SQLite：分钟线是**事后校验/诊断佐证**的旁路数据，
 * 单日单票几十根、全市场×多周期体量会挤占 market.db 的事务与备份；
 * 按日文件可独立清理、坏文件只影响一天，且天然按 (code,date) 点查。
 *
 * <p>原子写（tmp → ATOMIC_MOVE）；重复抓取按分钟合并（新数据覆盖同分钟旧数据），
 * 因此分批拉 640 根不会截断已存的多日数据。损坏文件记 warn、删除、视为无数据。
 */
public final class MinuteStore {

    private static final Logger LOG = LoggerFactory.getLogger(MinuteStore.class);

    private final Path root;
    private final boolean enabled;

    public MinuteStore(Path root) {
        this(root, true);
    }

    public MinuteStore(Path root, boolean enabled) {
        this.root = root;
        this.enabled = enabled;
    }

    /** 生产入口：默认开启；{@code -Dminute.store.enabled=false} 关闭（不读不写不建目录）。 */
    public static MinuteStore fromEnvironment() {
        boolean enabled = Boolean.parseBoolean(
            System.getProperty("minute.store.enabled", "true"));
        return new MinuteStore(DataLayout.dataRoot().resolve("store/minute"), enabled);
    }

    public boolean enabled() { return enabled; }

    public Path root() { return root; }

    /** 单日文件路径（测试/运维用）。 */
    public Path file(String code, MinutePeriod period, LocalDate date) {
        String c = TickerNormalizer.normalize(code);
        return root.resolve(period.key()).resolve(c).resolve(date + ".jsonl.gz");
    }

    /**
     * 读取某代码某日分钟线（按时间升序）。
     *
     * @return 无文件/禁用/损坏 → 空列表
     */
    public List<MinuteBar> load(String code, MinutePeriod period, LocalDate date) {
        if (!enabled || period == null || date == null) return List.of();
        String c = TickerNormalizer.normalize(code);
        if (c.isEmpty()) return List.of();
        var reader = analytics();
        if (reader != null) {
            try {
                var bars = reader.minuteBars(c, period, date);
                if (bars != null) return bars;
            } catch (Exception e) {
                LOG.warn("MinuteStore: 分析层读取失败，回退文件 {} {} {}: {}",
                    c, period.key(), date, e.getMessage());
            }
        }
        return loadFromFile(c, period, date);
    }

    private List<MinuteBar> loadFromFile(String c, MinutePeriod period, LocalDate date) {
        Path f = file(c, period, date);
        if (!Files.isRegularFile(f)) return List.of();
        var rows = new ArrayList<MinuteBar>();
        try (var in = new BufferedReader(new InputStreamReader(
                new GZIPInputStream(Files.newInputStream(f)), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.isBlank()) continue;
                MinuteBar b = parseRow(line, date);
                if (b != null) rows.add(b);
            }
        } catch (Exception e) {
            LOG.warn("MinuteStore: 读取失败，删除坏文件 {}: {}", f, e.getMessage());
            try { Files.deleteIfExists(f); } catch (Exception ignored) { /* best effort */ }
            return List.of();
        }
        rows.sort((a, b) -> a.time().compareTo(b.time()));
        return rows;
    }

    private DuckDbAnalyticsReader analytics() {
        try {
            Path expected = DataLayout.dataRoot().resolve("store/minute")
                .toAbsolutePath().normalize();
            if (!root.toAbsolutePath().normalize().equals(expected)) return null;
            var r = DuckDbAnalyticsReader.fromEnvironment();
            return r != null && r.manifestReady() ? r : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 已落盘的交易日（升序）。 */
    public List<LocalDate> dates(String code, MinutePeriod period) {
        if (!enabled || period == null) return List.of();
        String c = TickerNormalizer.normalize(code);
        if (c.isEmpty()) return List.of();
        var reader = analytics();
        if (reader != null) {
            try {
                var ds = reader.minuteDates(c, period);
                if (ds != null) return ds;
            } catch (Exception e) {
                LOG.warn("MinuteStore: 分析层 dates 失败，回退目录 {} {}: {}",
                    c, period.key(), e.getMessage());
            }
        }
        Path dir = root.resolve(period.key()).resolve(c);
        if (!Files.isDirectory(dir)) return List.of();
        var out = new ArrayList<LocalDate>();
        try (var s = Files.list(dir)) {
            s.forEach(p -> {
                String name = p.getFileName().toString();
                if (!name.endsWith(".jsonl.gz")) return;
                try {
                    out.add(LocalDate.parse(name.substring(0, name.length() - ".jsonl.gz".length())));
                } catch (Exception ignored) { /* 非日期文件忽略 */ }
            });
        } catch (Exception e) {
            LOG.warn("MinuteStore: 列目录失败 {}: {}", dir, e.getMessage());
            return List.of();
        }
        out.sort(LocalDate::compareTo);
        return out;
    }

    /**
     * 保存一批分钟线，按交易日分组、与既有文件按分钟合并后原子写。
     *
     * @return 实际写入的交易日数；禁用/空输入返回 0
     */
    public int save(String code, MinutePeriod period, List<MinuteBar> bars) {
        if (!enabled || period == null || bars == null || bars.isEmpty()) return 0;
        String c = TickerNormalizer.normalize(code);
        if (c.isEmpty()) return 0;
        var byDate = new TreeMap<LocalDate, List<MinuteBar>>();
        for (MinuteBar b : bars) {
            if (b == null || b.date() == null || b.time() == null) continue;
            byDate.computeIfAbsent(b.date(), k -> new ArrayList<>()).add(b);
        }
        int written = 0;
        for (var e : byDate.entrySet()) {
            try {
                if (writeDay(c, period, e.getKey(), e.getValue())) written++;
            } catch (Exception ex) {
                LOG.warn("MinuteStore: 写入失败（不影响其它日期）{} {} {}: {}",
                    c, period.key(), e.getKey(), ex.getMessage());
            }
        }
        return written;
    }

    private boolean writeDay(String code, MinutePeriod period, LocalDate date,
                             List<MinuteBar> fresh) throws Exception {
        Path f = file(code, period, date);
        var merged = new TreeMap<Integer, MinuteBar>();
        for (MinuteBar b : loadFromFile(code, period, date)) merged.put(b.hhmm(), b);
        for (MinuteBar b : fresh) merged.put(b.hhmm(), b);
        if (merged.isEmpty()) return false;

        Path tmp = f.resolveSibling(f.getFileName() + ".tmp-" + ProcessHandle.current().pid()
            + "-" + System.nanoTime());
        Files.createDirectories(f.getParent());
        try (var out = new BufferedWriter(new OutputStreamWriter(
                new GZIPOutputStream(Files.newOutputStream(tmp)), StandardCharsets.UTF_8))) {
            for (MinuteBar b : merged.values()) {
                out.write(toJson(b));
                out.newLine();
            }
        }
        try {
            Files.move(tmp, f, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        }
        LOG.debug("MinuteStore: saved {} {} -> {} bars={}", code, period.key(), f, merged.size());
        return true;
    }

    private static String toJson(MinuteBar b) {
        var o = JsonUtils.object();
        o.put("t", String.format("%02d:%02d", b.time().getHour(), b.time().getMinute()));
        o.put("o", b.open());
        o.put("h", b.high());
        o.put("l", b.low());
        o.put("c", b.close());
        o.put("v", b.volume());
        if (b.turnoverPct() != 0) o.put("to", b.turnoverPct());
        return JsonUtils.toJson(o);
    }

    private static MinuteBar parseRow(String line, LocalDate date) {
        try {
            JsonObject o = JsonUtils.parseObject(line);
            String t = o.getString("t");
            if (t == null || t.length() < 5) return null;
            LocalTime time = LocalTime.of(
                Integer.parseInt(t.substring(0, 2)),
                Integer.parseInt(t.substring(3, 5)));
            BigDecimal open = o.getBigDecimal("o");
            BigDecimal high = o.getBigDecimal("h");
            BigDecimal low = o.getBigDecimal("l");
            BigDecimal close = o.getBigDecimal("c");
            if (open == null || high == null || low == null || close == null) return null;
            Long vol = o.getLong("v");
            Double to = o.getDouble("to");
            return new MinuteBar(date, time, open, high, low, close,
                vol != null ? vol : 0L, to != null ? to : 0.0);
        } catch (Exception e) {
            return null;
        }
    }

    /** 覆盖统计（运维/诊断用）：周期 → 代码数 / 文件数 / 字节数。 */
    public Map<String, Object> stats() {
        var out = new LinkedHashMap<String, Object>();
        out.put("enabled", enabled);
        out.put("root", root.toString());
        if (!enabled) return out;
        for (MinutePeriod p : MinutePeriod.values()) {
            Path pdir = root.resolve(p.key());
            int codes = 0;
            int files = 0;
            long bytes = 0;
            if (Files.isDirectory(pdir)) {
                try (var s = Files.list(pdir)) {
                    for (Path c : s.toList()) {
                        if (!Files.isDirectory(c)) continue;
                        codes++;
                        try (var fs = Files.list(c)) {
                            for (Path f : fs.toList()) {
                                if (!Files.isRegularFile(f)) continue;
                                files++;
                                try { bytes += Files.size(f); } catch (Exception ignored) { }
                            }
                        } catch (Exception ignored) { }
                    }
                } catch (Exception ignored) { }
            }
            var m = new LinkedHashMap<String, Object>();
            m.put("codes", codes);
            m.put("files", files);
            m.put("bytes", bytes);
            out.put(p.key(), m);
        }
        return out;
    }
}
