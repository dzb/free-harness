package com.jujin.harness.factor.panel;

import com.jujin.harness.factor.dsl.DslArtifact;
import com.jujin.harness.factor.dsl.FactorDslRegistry;
import com.jujin.harness.market.analytics.DuckDbAnalyticsReader;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.kernel.FactorPanelRevision;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 自定义因子面板存储（E5a）：key 由因子版本/源码 hash/DSL 版本/字段版本/参数/universe/
 * 数据修订共同决定；按日期 JSON 文件 0600 原子读写。
 */
public class CustomFactorPanelStore {

    /** 面板 key：任一维度变化都必须重新计算。 */
    public record PanelKey(
        String factorRef,
        int version,
        String sourceHash,
        int dslVersion,
        int fieldRegistry,
        String paramsHash,
        String universe,
        String dataRevision
    ) {}

    private final Path root;
    private final FactorDslRegistry registry;
    private final Supplier<String> dataRevision;

    /**
     * 单 JVM 进程内存储读写锁：仅保护单次存储操作。
     * read/has/stats 持读锁（可并发）；write/delete 持写锁（独占，与读/删/清理互斥）；
     * cleanup 持写锁。多进程共享数据目录不提供跨进程互斥（单实例部署假设，跨进程由
     * 外部运维/文件系统保证）。
     */
    private static final java.util.concurrent.locks.ReentrantReadWriteLock ACCESS =
        new java.util.concurrent.locks.ReentrantReadWriteLock();

    /** 长时活跃租约计数（独立于 ACCESS）：>0 表示有 factor_run/screen 等长时面板使用者，cleanup 应跳过。 */
    private static final java.util.concurrent.atomic.AtomicInteger ACTIVE_LEASES =
        new java.util.concurrent.atomic.AtomicInteger();

    /** 共享租约：长时面板阶段持有；close 幂等（只减一次）。必须 try-with-resources 保证释放。 */
    public interface Lease extends AutoCloseable {
        @Override void close();
    }

    private static final class ActiveLease implements Lease {
        private final java.util.concurrent.atomic.AtomicBoolean closed =
            new java.util.concurrent.atomic.AtomicBoolean();
        @Override public void close() {
            if (closed.compareAndSet(false, true)) ACTIVE_LEASES.decrementAndGet();
        }
    }

    /** 获取长时活跃租约（仅在登记瞬间持 ACCESS 读锁，避免与 cleanup 写锁检查竞态；close 幂等）。 */
    public static Lease acquireSharedLease() {
        var lock = ACCESS.readLock();
        lock.lock();
        try {
            ACTIVE_LEASES.incrementAndGet();
            return new ActiveLease();
        } finally {
            lock.unlock();
        }
    }

    /** 配置 factor.customPanel.maxBytes：缺省/负值/非数字 → 512MB。 */
    public static long configuredMaxBytes() {
        String raw = System.getProperty("factor.customPanel.maxBytes");
        if (raw == null || raw.isBlank()) return 512L * 1024 * 1024;
        try {
            long v = Long.parseLong(raw.strip());
            return v < 0 ? 512L * 1024 * 1024 : v;
        } catch (NumberFormatException e) {
            return 512L * 1024 * 1024;
        }
    }

    /** 默认构造：factors/values/panels + 当前因子修订（与 FactorRunService 同路径）。 */
    public CustomFactorPanelStore() {
        this(DataLayout.factorsDir().resolve("values").resolve("panels"),
            new FactorDslRegistry(DataLayout.factorsDir()),
            () -> FactorPanelRevision.current(DataLayout.runtimeDir()));
    }

    public CustomFactorPanelStore(Path root, FactorDslRegistry registry,
                                  Supplier<String> dataRevisionSupplier) {
        this.root = root;
        this.registry = registry;
        this.dataRevision = dataRevisionSupplier == null ? () -> "r0" : dataRevisionSupplier;
    }

    /** 解析因子并计算面板 key（不含数据执行）。 */
    public PanelKey key(String factorRef, Map<String, Object> params, String universe) {
        DslArtifact artifact = registry.resolve(factorRef);
        if (artifact == null) throw new IllegalArgumentException("因子不存在: " + factorRef);
        String paramsHash = paramsHash(params);
        // field contract upgrades (e.g. volume v2 = shares) must invalidate panels built
        // from an older artifact snapshot even before the artifact is recreated.
        int effectiveFieldRegistry = Math.max(artifact.fieldRegistry(),
            FactorDslRegistry.FIELD_REGISTRY);
        return new PanelKey("custom:" + artifact.id() + "@" + artifact.version(),
            artifact.version(), artifact.sourceHash(),
            artifact.dslVersion(), effectiveFieldRegistry, paramsHash,
            universe == null || universe.isBlank() ? "CN"
                : universe.strip().toUpperCase(java.util.Locale.ROOT),
            dataRevision.get());
    }

    /** 参数 hash（与面板 key 同口径）：params canonical JSON（键排序）的 SHA-256；null=空。 */
    public static String paramsHash(Map<String, Object> params) {
        return sha256(com.jujin.freeway.commons.json.JsonUtils.toJson(
            new java.util.TreeMap<>(params == null ? Map.of() : params)));
    }

    public void write(PanelKey key, String date, Map<String, Double> values) {
        if (key == null || !validDate(date)) {
            throw new IllegalArgumentException("key/date 非法");
        }
        var lock = ACCESS.writeLock();
        lock.lock();
        try {
            if (rootBlocked()) {
                throw new IllegalArgumentException("自定义面板根目录不可用（symlink 或非目录）");
            }
            Path dir = keyDir(key);
            java.nio.file.Files.createDirectories(dir);
            com.jujin.harness.kernel.AtomicWrite.writePrivate(
                dir.resolve(date + ".json"),
                com.jujin.freeway.commons.json.JsonUtils.toJson(
                    values == null ? Map.of() : values) + "\n");
        } catch (java.io.IOException e) {
            throw new IllegalStateException("面板写入失败: " + e.getMessage(), e);
        } finally {
            lock.unlock();
        }
    }

    public Map<String, Double> read(PanelKey key, String date) {
        if (key == null || !validDate(date)) return Map.of();
        var lock = ACCESS.readLock();
        lock.lock();
        try {
            if (rootBlocked()) return Map.of();
            var reader = analytics();
            if (reader != null) {
                try {
                    var pq = reader.customFactorPanelRows(
                        keyDir(key).getFileName().toString(), java.time.LocalDate.parse(date));
                    if (pq != null && !pq.isEmpty()) return pq;
                } catch (Exception ignored) {
                    // 分析层失败回退 JSON 文件
                }
            }
            Path file = keyDir(key).resolve(date + ".json");
            if (!java.nio.file.Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                return Map.of();
            }
            var o = com.jujin.freeway.commons.json.JsonUtils.parseObject(
                java.nio.file.Files.readString(file, StandardCharsets.UTF_8));
            var out = new java.util.LinkedHashMap<String, Double>();
            for (String k : o.keySet()) {
                Object v = o.get(k);
                if (v instanceof Number n) out.put(k, n.doubleValue());
            }
            return Map.copyOf(out);
        } catch (RuntimeException | java.io.IOException e) {
            return Map.of();
        } finally {
            lock.unlock();
        }
    }

    public boolean has(PanelKey key, String date) {
        if (key == null || !validDate(date)) return false;
        var lock = ACCESS.readLock();
        lock.lock();
        try {
            if (rootBlocked()) return false;
            var reader = analytics();
            if (reader != null) {
                try {
                    var found = reader.customFactorPanelExists(
                        keyDir(key).getFileName().toString(), java.time.LocalDate.parse(date));
                    if (Boolean.TRUE.equals(found)) return true;
                } catch (Exception ignored) {
                    // 分析层失败回退文件检查
                }
            }
            return java.nio.file.Files.isRegularFile(keyDir(key).resolve(date + ".json"),
                java.nio.file.LinkOption.NOFOLLOW_LINKS);
        } finally {
            lock.unlock();
        }
    }

    private DuckDbAnalyticsReader analytics() {
        try {
            Path expected = DataLayout.factorsDir().resolve("values").resolve("panels")
                .toAbsolutePath().normalize();
            if (!root.toAbsolutePath().normalize().equals(expected)) return null;
            var r = DuckDbAnalyticsReader.fromEnvironment();
            return r != null && r.manifestReady() ? r : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 删除某 key/date 面板（失败静默 false；空目录顺带清理）。 */
    public boolean delete(PanelKey key, String date) {
        if (key == null || !validDate(date)) return false;
        var lock = ACCESS.writeLock();
        lock.lock();
        try {
            if (rootBlocked()) return false;
            Path dir = keyDir(key);
            boolean deleted = java.nio.file.Files.deleteIfExists(dir.resolve(date + ".json"));
            try (var files = java.nio.file.Files.list(dir)) {
                if (files.findAny().isEmpty()) java.nio.file.Files.deleteIfExists(dir);
            } catch (java.io.IOException ignored) { }
            return deleted;
        } catch (java.io.IOException e) {
            return false;
        } finally {
            lock.unlock();
        }
    }

    Path keyDir(PanelKey key) {
        String material = key.factorRef() + "|" + key.version() + "|" + key.sourceHash()
            + "|" + key.dslVersion() + "|" + key.fieldRegistry() + "|" + key.paramsHash()
            + "|" + key.universe() + "|" + key.dataRevision();
        return root.resolve(sha256(material));
    }

    /** key 目录名必须为 64 位小写 hex（sha256）；stats/cleanup 只扫描这类目录。 */
    static boolean isKeyDirName(String name) {
        return name != null && name.matches("[0-9a-f]{64}");
    }

    /** root symlink 或非目录时拒绝读写删（NOFOLLOW 边界；root 缺失视为可创建/空）。 */
    private boolean rootBlocked() {
        try {
            if (java.nio.file.Files.isSymbolicLink(root)) return true;
            if (java.nio.file.Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                && !java.nio.file.Files.isDirectory(root,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS)) return true;
            return false;
        } catch (RuntimeException e) {
            return true;
        }
    }

    private static boolean validDate(String date) {
        if (date == null || !date.matches("\\d{4}-\\d{2}-\\d{2}")) return false;
        try {
            java.time.LocalDate.parse(date);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 绑定的因子注册表（参数校验/面板 key 解析共用；可能为 null）。 */
    public FactorDslRegistry registry() { return registry; }


    /** 面板占用统计：{root, files, keys, bytes, firstDate, lastDate}（仅合法日期 .json）。 */
    public Map<String, Object> stats() {
        var lock = ACCESS.readLock();
        lock.lock();
        long files = 0, keys = 0, bytes = 0;
        String firstDate = null, lastDate = null;
        try {
            if (java.nio.file.Files.isDirectory(root,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                try (var dirs = java.nio.file.Files.list(root)) {
                    for (Path dir : dirs.toList()) {
                        if (!isKeyDirName(dir.getFileName().toString())) continue;
                        if (!java.nio.file.Files.isDirectory(dir,
                            java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                        long dirFiles = 0;
                        try (var entries = java.nio.file.Files.list(dir)) {
                            for (Path f : entries.toList()) {
                                if (!java.nio.file.Files.isRegularFile(f,
                                    java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                                String name = f.getFileName().toString();
                                if (!name.endsWith(".json")) continue;
                                String date = name.substring(0, name.length() - 5);
                                if (!validDate(date)) continue;
                                long size;
                                try {
                                    size = java.nio.file.Files.size(f);
                                } catch (java.io.IOException e) { continue; }
                                dirFiles++;
                                files++;
                                bytes += size;
                                if (firstDate == null || date.compareTo(firstDate) < 0) firstDate = date;
                                if (lastDate == null || date.compareTo(lastDate) > 0) lastDate = date;
                            }
                        } catch (java.io.IOException ignored) { }
                        if (dirFiles > 0) keys++;
                    }
                } catch (java.io.IOException ignored) { }
            }
        } finally {
            lock.unlock();
        }
        var out = new java.util.LinkedHashMap<String, Object>();
        out.put("root", root.toString());
        out.put("files", files);
        out.put("keys", keys);
        out.put("bytes", bytes);
        out.put("firstDate", firstDate);
        out.put("lastDate", lastDate);
        return out;
    }

    /**
     * 自定义面板清理（best-effort，不抛）：先非阻塞抢写锁，抢不到 → skipped（不删）；
     * 抢到后 DbActivityGuard.beginCleanup() 获取独立清理租约（运行/采集/回测等待/维护 → skipped）；
     * 删除 1 小时前陈旧 *.tmp；maxBytes>0 时从最旧日期起整日裁剪直到 keptBytes<=maxBytes；
     * maxBytes<=0 不裁剪；删除全部空 key 目录（含原本为空）；symlink 目录/文件跳过。
     */
    public Map<String, Object> cleanup(long maxBytes) {
        var out = new java.util.LinkedHashMap<String, Object>();
        out.put("maxBytes", maxBytes);
        if (ACTIVE_LEASES.get() > 0) {
            out.put("skipped", "自定义面板正在使用中，跳过清理");
            return out;
        }
        if (!ACCESS.writeLock().tryLock()) {
            out.put("skipped", "自定义面板正在使用中，跳过清理");
            return out;
        }
        boolean guardHeld = false;
        long freedBytes = 0, removedFiles = 0, removedDirs = 0, prunedDates = 0;
        long staleTempsRemoved = 0, keptBytes = 0;
        try {
            // 拿写锁后复查活跃租约（关闭检查窗口），再取独立清理租约。
            if (ACTIVE_LEASES.get() > 0) {
                out.put("skipped", "自定义面板正在使用中，跳过清理");
                return out;
            }
            guardHeld = com.jujin.harness.kernel.DbActivityGuard.beginCleanup();
            if (!guardHeld) {
                out.put("skipped", "系统运行中或数据采集中，跳过自定义面板清理");
                return out;
            }
            if (ACTIVE_LEASES.get() > 0) {
                out.put("skipped", "自定义面板正在使用中，跳过清理");
                return out;
            }
            if (java.nio.file.Files.isDirectory(root,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                record PanelFile(String date, Path path, long size) { }
                var byDate = new java.util.TreeMap<String, java.util.List<PanelFile>>();
                long cutoff = System.currentTimeMillis() - 3_600_000L;
                var keyDirs = new java.util.ArrayList<Path>();
                try (var dirs = java.nio.file.Files.list(root)) {
                    for (Path d : dirs.toList()) {
                        if (!isKeyDirName(d.getFileName().toString())) continue;
                        if (java.nio.file.Files.isDirectory(d,
                            java.nio.file.LinkOption.NOFOLLOW_LINKS)) keyDirs.add(d);
                    }
                } catch (java.io.IOException ignored) { }
                for (Path dir : keyDirs) {
                    java.util.List<Path> entries;
                    try (var fs = java.nio.file.Files.list(dir)) {
                        entries = fs.toList();
                    } catch (java.io.IOException e) { continue; }
                    for (Path f : entries) {
                        try {
                            if (!java.nio.file.Files.isRegularFile(f,
                                java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                            String name = f.getFileName().toString();
                            if (name.endsWith(".tmp")) {
                                long mtime = java.nio.file.Files.getLastModifiedTime(f,
                                    java.nio.file.LinkOption.NOFOLLOW_LINKS).toMillis();
                                if (mtime < cutoff) {
                                    try {
                                        if (java.nio.file.Files.deleteIfExists(f)) {
                                            staleTempsRemoved++;
                                        }
                                    } catch (java.io.IOException ignored) { }
                                }
                            } else if (name.endsWith(".json")) {
                                String date = name.substring(0, name.length() - 5);
                                if (!validDate(date)) continue;
                                long size = java.nio.file.Files.size(f);
                                byDate.computeIfAbsent(date, k -> new java.util.ArrayList<>())
                                    .add(new PanelFile(date, f, size));
                                keptBytes += size;
                            }
                        } catch (java.io.IOException ignored) { }
                    }
                }
                if (maxBytes > 0) {
                    for (var entry : byDate.entrySet()) {
                        if (keptBytes <= maxBytes) break;
                        boolean deletedAny = false;
                        for (PanelFile pf : entry.getValue()) {
                            try {
                                if (java.nio.file.Files.deleteIfExists(pf.path())) {
                                    long size = pf.size();
                                    keptBytes -= size;
                                    freedBytes += size;
                                    removedFiles++;
                                    deletedAny = true;
                                }
                            } catch (java.io.IOException ignored) { }
                        }
                        if (deletedAny) prunedDates++;
                    }
                }
                // 删除全部空 key 目录（含原本就空；非空目录保留；symlink 已跳过）
                for (Path dir : keyDirs) {
                    try {
                        if (!isKeyDirName(dir.getFileName().toString())) continue;
                        if (!java.nio.file.Files.isDirectory(dir,
                            java.nio.file.LinkOption.NOFOLLOW_LINKS)) continue;
                        boolean empty;
                        try (var fs = java.nio.file.Files.list(dir)) {
                            empty = fs.findAny().isEmpty();
                        }
                        if (empty && java.nio.file.Files.deleteIfExists(dir)) removedDirs++;
                    } catch (java.io.IOException ignored) { }
                }
            }
        } catch (RuntimeException ignored) {
            // best-effort
        } finally {
            if (guardHeld) com.jujin.harness.kernel.DbActivityGuard.endCleanup();
            ACCESS.writeLock().unlock();
        }
        out.put("freedBytes", freedBytes);
        out.put("removedFiles", removedFiles);
        out.put("removedDirs", removedDirs);
        out.put("prunedDates", prunedDates);
        out.put("keptBytes", keptBytes);
        out.put("staleTempsRemoved", staleTempsRemoved);
        return out;
    }

    protected Path root() { return root; }

    static String sha256(String text) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(text.getBytes(StandardCharsets.UTF_8));
            var sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(text.hashCode());
        }
    }
}
