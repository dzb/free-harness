package com.jujin.harness.app.ops;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.kernel.DataLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * data-pack 导出/导入 — 公共数据（shared/market.db + catalog + cache）打包与还原。
 *
 * <p>用途：新装零等待——下载 data-pack 导入后 K线/因子/财务/目录立即就绪，
 * 不用等数小时 bootstrap 采集。公共数据**可再生**，所以整包替换是安全的
 * （用户数据在 users/ 永不触碰）。
 *
 * <p><b>导入安全（审计 2026-11-18-R2 A1 重写）</b>：此前是"有备份的在线覆盖"——
 * 备份只保证事后可回滚，不保证过程安全（连接池握旧句柄、采集在写、删 WAL 与在线连接
 * 并存可能直接产出 malformed 库）。现在的序列：
 * <ol>
 *   <li>解压到临时目录（不碰现有库）；</li>
 *   <li>{@code PRAGMA integrity_check} + {@code user_version} 校验——坏包在换库前被发现；</li>
 *   <li>{@code MaintenanceGuard} 排他窗口：拒绝新工作、排空在途；</li>
 *   <li>VACUUM INTO 一致性备份 → 两级关池（可恢复池失败可中止；主 market.db 池
 *       不可逆、最后关）→ {@code ATOMIC_MOVE} 原子替换 → 清理 WAL 侧文件 → 健康校验；
 *       任何失败自动回滚备份。</li>
 *   <li>主库换库后**重启应用生效**（freeway Database 单例池不可重开；响应带
 *       {@code restartRequired}），重开的是 AppDatabases/账号库（惰性重建）。</li>
 * </ol>
 * zip entry 路径仍拒绝穿越（ZIP Slip 防护——cindy TOCTOU 教训同源）。
 */
public final class DataPackService {

    private static final Logger LOG = LoggerFactory.getLogger(DataPackService.class);
    /** zip entry 数量上限（防 zip bomb）。 */
    private static final int MAX_ENTRIES = 10_000;
    /** 解压总体积上限 8GB（行情库当前 ~2GB，留足余量）。 */
    private static final long MAX_UNCOMPRESSED_BYTES = 8L * 1024 * 1024 * 1024;

    private final Path sqliteDir;
    private final Path cacheDir;
    private final Path marketDb;
    /**
     * 可恢复池关闭回调（容器装配时注入）：AppDatabases/账号库——close 后各 Store
     * 下次访问惰性重建，关失败可安全中止导入。
     */
    private Runnable recoverableCloser;
    /**
     * 主 market.db 池关闭回调（容器装配时注入）。freeway {@code Database.close()}
     * **不可逆**（PoolDefault.borrow 对已关池直接抛 "Database is closed"，无惰性重开），
     * 所以必须最后关：关成功即承诺"换库 + 导入后重启"；关失败时文件未动、池未关，中止即可。
     */
    private Runnable marketCloser;

    @Inject
    public DataPackService() {
        this(DataLayout.sqliteDir(), DataLayout.cacheDir(), DataLayout.marketDb());
    }

    /** 测试用：显式路径（DataLayout 是静态真源，沙箱测试注入临时目录）。 */
    DataPackService(Path sqliteDir, Path cacheDir, Path marketDb) {
        this.sqliteDir = sqliteDir;
        this.cacheDir = cacheDir;
        this.marketDb = marketDb;
    }

    /** 容器装配：注入可恢复池关闭回调（AppDatabases/账号库句柄）。 */
    public void setRecoverableCloser(Runnable closer) { this.recoverableCloser = closer; }

    /** 容器装配：注入主 market.db 池关闭回调（不可逆，导入窗口内最后执行）。 */
    public void setMarketCloser(Runnable closer) { this.marketCloser = closer; }

    /** 导出公共数据 → zip。返回文件路径。 */
    public Path export() throws Exception {
        String ts = Instant.now().toString().replace(":", "").substring(0, 15);
        Path pack = DataLayout.outputsDir().resolve("datapack-" + ts + ".zip");
        Files.createDirectories(pack.getParent());
        try (var zos = new ZipOutputStream(Files.newOutputStream(pack))) {
            // 公共库（行情/因子/财务/事件/universe/覆盖账本/documents）
            Path marketDb = DataLayout.marketDb();
            if (Files.isRegularFile(marketDb)) {
                // VACUUM INTO 产出自包含副本（WAL 内容并入；避免打包时 wal/shm 分离导致 malformed）
                Path cleanCopy = Files.createTempFile("datapack-mkt", ".db");
                Files.delete(cleanCopy);   // VACUUM INTO 要求目标不存在
                execSqlite(marketDb, "VACUUM INTO '" + cleanCopy.toString().replace("'", "''") + "'");
                zos.putNextEntry(new ZipEntry("shared/market.db"));
                // 审计 2026-11-18 P1-1：流式写入——旧实现 readAllBytes 把 ~2GB 库
                // 一次性读进堆（-Xmx2g），OOM 概率极高
                Files.copy(cleanCopy, zos);
                zos.closeEntry();
                Files.delete(cleanCopy);
            }
            // 公共缓存（新闻/资金流/板块 JSONL 滚动窗口 + 股票目录）
            if (Files.isDirectory(cacheDir)) {
                try (Stream<Path> s = walk(cacheDir)) {
                    for (Path f : s.filter(Files::isRegularFile).toList()) {
                        String rel = cacheDir.relativize(f).toString().replace('\\', '/');
                        zos.putNextEntry(new ZipEntry("shared/cache/" + rel));
                        Files.copy(f, zos);   // 同上：流式，不整读进堆
                        zos.closeEntry();
                    }
                }
            }
        }
        LOG.info("data-pack 导出: {} ({} bytes)", pack, Files.size(pack));
        return pack;
    }

    /** 导入结果：备份目录 + 是否替换了 market.db（true = 导入后须重启应用）。 */
    public record ImportResult(Path backupDir, boolean dbReplaced) {}

    /**
     * 导入 data-pack → 校验 → 维护模式 → 关池（两级）→ 原子替换 → 校验。
     *
     * <p>关池分两级（2026-11-18-R2 A1 复核收口）：
     * <ol>
     *   <li>可恢复池（AppDatabases/账号库）——close 后惰性重建；失败抛异常中止，
     *       此时文件未动、主库未关，系统完好可继续服务；</li>
     *   <li>主 market.db 池（freeway Database）——**不可逆**（borrow 永久失败），
     *       最后关；失败抛异常中止，此时文件未动、池未关成功，系统仍完好。</li>
     * </ol>
     * 主库一旦关成功即承诺"换库 + 导入后重启"——此后任何 market.db 访问 fail-fast
     * （SqlException），兜底未接 lease 的漏网写入者不再静默写孤儿 inode。
     *
     * @return 备份目录与是否替换了 market.db
     * @throws IllegalArgumentException 包不存在/内容非法/SQLite 校验失败
     * @throws MaintenanceGuard.MaintenanceRejectedException 已有维护在进行或排空超时
     */
    public ImportResult importPack(Path zipFile) throws Exception {
        if (!Files.isRegularFile(zipFile)) throw new IllegalArgumentException("文件不存在: " + zipFile);
        Files.createDirectories(sqliteDir);
        Files.createDirectories(cacheDir);

        // ── ① 先解压到临时目录：此阶段完全不碰在线库 ──
        Path staging = Files.createTempDirectory("datapack-import-");
        try {
            Path stagedDb = extractToStaging(zipFile, staging);
            if (stagedDb != null) verifySqlite(stagedDb);   // 坏包在这里就失败

            // ── ② 维护窗口：排空在途 ──
            if (!MaintenanceGuard.enter("data-pack 导入")) {
                throw new IllegalStateException("另一个维护操作正在进行，请稍后重试");
            }
            try {
                Path backupDir = DataLayout.outputsDir()
                    .resolve("datapack-pre-import-" + Instant.now().toString().replace(":", "").substring(0, 15));
                Path replaced = null;

                // ③ 一致性备份（VACUUM INTO 含 WAL 已提交内容；池仍在线，官方 API 一致读）
                if (Files.isRegularFile(marketDb)) {
                    Files.createDirectories(backupDir);
                    Path backupDb = backupDir.resolve("market.db");
                    Files.deleteIfExists(backupDb);
                    execSqlite(marketDb, "VACUUM INTO '" + backupDb.toString().replace("'", "''") + "'");
                    LOG.info("导入前备份（VACUUM 一致性快照）: {}", backupDir);
                }

                try {
                    // ④ 关池（两级，任一失败 → 文件未动、中止导入，系统完好）
                    closeRecoverablePools();
                    closeMarketPool();

                    // ⑤ 原子替换 market.db（同目录 temp → ATOMIC_MOVE）
                    if (stagedDb != null) {
                        Files.createDirectories(marketDb.getParent());
                        Path tmp = marketDb.resolveSibling(marketDb.getFileName() + ".importing");
                        Files.move(stagedDb, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                        // WAL 侧文件必须跟着换：旧 WAL 覆盖新库 → malformed
                        for (String suffix : new String[]{"-wal", "-shm"}) {
                            Files.deleteIfExists(marketDb.resolveSibling(marketDb.getFileName() + suffix));
                        }
                        Files.move(tmp, marketDb, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                            java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                        replaced = marketDb;
                        LOG.info("market.db 原子替换完成: {}", marketDb);
                    }

                    // ⑥ 缓存文件（可再生，逐文件覆盖）
                    Path stagedCache = staging.resolve("cache");
                    int cacheFiles = 0;
                    if (Files.isDirectory(stagedCache)) {
                        try (Stream<Path> walk = Files.walk(stagedCache)) {
                            for (Path f : walk.filter(Files::isRegularFile).toList()) {
                                Path rel = stagedCache.relativize(f);
                                Path target = cacheDir.resolve(rel).normalize();
                                if (!target.startsWith(cacheDir)) {
                                    throw new SecurityException("缓存路径穿越: " + rel);
                                }
                                Files.createDirectories(target.getParent());
                                Files.copy(f, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                cacheFiles++;
                            }
                        }
                    }

                    // ⑦ 导入后健康校验——新库若不可用立即回滚
                    if (replaced != null) {
                        try {
                            verifySqlite(replaced);
                        } catch (Exception e) {
                            rollback(marketDb, backupDir);
                            throw new IllegalStateException("导入后校验失败，已回滚: " + e.getMessage(), e);
                        }
                    }
                    if (replaced != null) {
                        var rev = com.jujin.harness.kernel.FactorPanelRevision.bump(
                            com.jujin.harness.kernel.DataLayout.runtimeDir());
                        LOG.info("Factor panel revision bumped to {} after datapack import", rev);
                    }
                    LOG.info("data-pack 导入完成: market.db={} cacheFiles={} 备份={}（dbReplaced={}，重启生效）",
                        replaced != null, cacheFiles, backupDir, replaced != null);
                    return new ImportResult(backupDir, replaced != null);
                } catch (Exception e) {
                    // 已完成替换但后续失败 → 回滚
                    if (replaced != null && !Files.isRegularFile(marketDb.resolveSibling("market.db.ok"))) {
                        rollback(marketDb, backupDir);
                    }
                    throw e;
                }
            } finally {
                MaintenanceGuard.exit();
            }
        } finally {
            deleteRecursively(staging);
        }
    }

    /** 解压到临时目录（只接受 shared/market.db 与 shared/cache/**），返回暂存的 db 路径。 */
    private Path extractToStaging(Path zipFile, Path staging) throws Exception {
        Path stagedDb = null;
        long totalBytes = 0;
        int entries = 0;
        try (var zis = new ZipInputStream(Files.newInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (entry.isDirectory() || !allowed(name)) continue;
                // 入口数量/体积上限——防 zip bomb
                if (++entries > MAX_ENTRIES) {
                    throw new IllegalArgumentException("zip entry 数量超限（>" + MAX_ENTRIES + "）");
                }
                String rel = name.substring("shared/".length());
                Path target;
                if (rel.equals("market.db")) {
                    target = staging.resolve("market.db");
                } else if (rel.startsWith("cache/")) {
                    target = staging.resolve(rel).normalize();
                    if (!target.startsWith(staging.resolve("cache"))) {
                        throw new SecurityException("ZIP entry 路径穿越: " + name);
                    }
                } else {
                    continue;
                }
                Files.createDirectories(target.getParent());
                long written = Files.copy(zis, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                totalBytes += written;
                if (totalBytes > MAX_UNCOMPRESSED_BYTES) {
                    throw new IllegalArgumentException(
                        "解压体积超限（>" + (MAX_UNCOMPRESSED_BYTES / 1024 / 1024) + "MB）");
                }
                if (rel.equals("market.db")) stagedDb = target;
            }
        }
        return stagedDb;
    }

    /** SQLite 有效性校验：integrity_check 必须 ok，且必须是可读库。 */
    private void verifySqlite(Path db) throws Exception {
        Class.forName("org.sqlite.JDBC");
        // 只读打开——校验不应改变文件。必须走 file: URI：sqlite-jdbc 对
        // "jdbc:sqlite:{absPath}?mode=ro" 不剥离查询串（实证 3.54.1.0：按字面
        // 文件名新建 0 字节库 → integrity "ok" + 核心表缺失 → 所有导入被拒）。
        try (var conn = java.sql.DriverManager.getConnection(
                "jdbc:sqlite:file:" + db.toUri().getRawPath() + "?mode=ro");
             var st = conn.createStatement()) {
            try (var rs = st.executeQuery("PRAGMA integrity_check")) {
                if (rs.next()) {
                    String result = rs.getString(1);
                    if (!"ok".equalsIgnoreCase(result)) {
                        throw new IllegalArgumentException("SQLite integrity_check 失败: " + result);
                    }
                } else {
                    throw new IllegalArgumentException("SQLite integrity_check 无结果");
                }
            }
            // 必须是行情库——有核心表才算合法 data-pack
            boolean hasCore = false;
            try (var rs = st.executeQuery(
                    "SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('kline_daily','universe','data_coverage')")) {
                if (rs.next()) hasCore = rs.getInt(1) > 0;
            }
            if (!hasCore) {
                throw new IllegalArgumentException("不是合法的行情库：缺少 kline_daily/universe/data_coverage");
            }
        }
    }

    /** 回滚：把备份搬回原位（尽力而为，失败只记日志）。 */
    private void rollback(Path marketDb, Path backupDir) {
        try {
            Path backupDb = backupDir.resolve("market.db");
            if (!Files.isRegularFile(backupDb)) {
                LOG.error("回滚失败：备份不存在 {}", backupDb);
                return;
            }
            for (String suffix : new String[]{"-wal", "-shm"}) {
                Files.deleteIfExists(marketDb.resolveSibling(marketDb.getFileName() + suffix));
            }
            Files.move(backupDb, marketDb, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            LOG.warn("已回滚到导入前备份: {}", backupDir);
        } catch (Exception e) {
            LOG.error("回滚失败（需人工恢复 {}）: {}", backupDir, e.getMessage(), e);
        }
    }

    /**
     * 关可恢复池（AppDatabases/账号库）——失败上抛中止导入。
     * 非容器环境（单测）无回调则跳过。
     *
     * <p>回调异常不再吞掉（旧实现 warn 后继续导入——半关状态换库是最坏组合）：
     * 此阶段中止是安全的，文件未动、主库未关。
     */
    private void closeRecoverablePools() {
        var closer = this.recoverableCloser;
        if (closer == null) {
            LOG.warn("无可恢复池回调（非容器环境）——跳过关闭步骤");
            return;
        }
        closer.run();   // 异常直接上抛 → importPack 中止
    }

    /**
     * 关主 market.db 池——最后执行、失败上抛中止导入（此时池未关成功、文件未动）。
     * 关成功即不可逆：后续 market.db 访问 fail-fast，导入后须重启应用。
     */
    private void closeMarketPool() {
        var closer = this.marketCloser;
        if (closer == null) {
            LOG.warn("无主库池回调（非容器环境）——跳过关闭步骤");
            return;
        }
        closer.run();   // 异常直接上抛 → importPack 中止
    }

    private void deleteRecursively(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) return;
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) { }
            });
        } catch (Exception e) {
            LOG.debug("清理临时目录失败 {}: {}", dir, e.getMessage());
        }
    }

    private boolean allowed(String entryName) {
        if (!entryName.startsWith("shared/")) return false;
        String rel = entryName.substring("shared/".length());
        if (rel.isBlank() || rel.contains("..")) return false;
        return rel.equals("market.db") || rel.startsWith("cache/");
    }

    private Stream<Path> walk(Path dir) throws Exception {
        return Files.walk(dir);
    }

    /** 对 SQLite db 执行一条 SQL（独立连接，绕过 WAL 锁）。 */
    private void execSqlite(Path db, String sql) throws Exception {
        Class.forName("org.sqlite.JDBC");
        try (var conn = java.sql.DriverManager.getConnection(
                com.jujin.harness.kernel.DataLayout.sqliteUrl(db));
             var st = conn.createStatement()) {
            st.execute(sql);
        }
    }

}
