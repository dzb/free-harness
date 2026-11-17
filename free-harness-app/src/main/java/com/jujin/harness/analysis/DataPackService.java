package com.jujin.harness.analysis;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.market.DataLayout;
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
 * <p>安全：导入前自动备份现有 shared/ → shared.bak-{ts}（可回滚）；zip entry
 * 路径拒绝穿越（ZIP Slip 防护——cindy TOCTOU 教训同源）。
 */
public final class DataPackService {

    private static final Logger LOG = LoggerFactory.getLogger(DataPackService.class);
    private final Path sqliteDir;
    private final Path cacheDir;

    @Inject
    public DataPackService(@Inject("dataRoot") Path appDir) {
        this.sqliteDir = DataLayout.sqliteDir();
        this.cacheDir = DataLayout.cacheDir();
    }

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

    /** 导入 data-pack → 自动备份现有公共数据 → 解包覆盖。返回备份路径。 */
    public Path importPack(Path zipFile) throws Exception {
        if (!Files.isRegularFile(zipFile)) throw new IllegalArgumentException("文件不存在: " + zipFile);
        Files.createDirectories(sqliteDir);
        Files.createDirectories(cacheDir);

        // cindy 纪律：先备份再动。备份走 VACUUM INTO（一致性快照，含 WAL 已提交
        // 内容）——审计 2026-11-18 P1-1：Files.copy 只拷 .db 会漏 WAL 尾部事务，
        // 备份可能缺最后几笔提交。
        String ts = Instant.now().toString().replace(":", "").substring(0, 15);
        Path backupDir = DataLayout.outputsDir().resolve("datapack-pre-import-" + ts);
        Path oldDb = DataLayout.marketDb();
        if (Files.isRegularFile(oldDb)) {
            Files.createDirectories(backupDir);
            Path backupDb = backupDir.resolve("market.db");
            Files.deleteIfExists(backupDb);   // VACUUM INTO 要求目标不存在
            execSqlite(oldDb, "VACUUM INTO '" + backupDb.toString().replace("'", "''") + "'");
            LOG.info("导入前备份（VACUUM 一致性快照）: {}", backupDir);
        }

        long n = 0;
        try (var zis = new ZipInputStream(Files.newInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                String name = entry.getName();
                if (entry.isDirectory() || !allowed(name)) continue;
                String rel = name.substring("shared/".length());
                Path target;
                if (rel.equals("market.db")) {
                    target = DataLayout.marketDb();
                } else if (rel.startsWith("cache/")) {
                    target = cacheDir.resolve(rel.substring("cache/".length()));
                } else {
                    continue;
                }
                target = target.normalize();
                // 轮次 7 修复 #4：基准与实际目标根对齐——market.db 落 appDataDir
                //（HARNESS_APP_DIR 可指到 dataRoot 之外），cache 落 dataRoot
                var inAppDir = target.startsWith(DataLayout.appDataDir());
                var inDataRoot = target.startsWith(DataLayout.dataRoot());
                if (!inAppDir && !inDataRoot) {
                    throw new SecurityException("ZIP entry 路径穿越: " + name);
                }
                Files.createDirectories(target.getParent());
                Files.copy(zis, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                // WAL 侧文件必须跟着换——否则旧 WAL 覆盖刚导入的 db → malformed
                if (rel.equals("market.db")) {
                    for (String suffix : new String[]{"-wal", "-shm"}) {
                        try { Files.deleteIfExists(target.resolveSibling(target.getFileName() + suffix)); }
                        catch (Exception ignored) { }
                    }
                }
                n++;
            }
        }
        LOG.info("data-pack 导入完成: {} 个文件（备份 {}）", n, backupDir);
        return backupDir;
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
                com.jujin.harness.market.DataLayout.sqliteUrl(db));
             var st = conn.createStatement()) {
            st.execute(sql);
        }
    }

}
