package com.jujin.harness.market.store.db;

import com.jujin.harness.market.store.AccountStore;

import com.jujin.freeway.db.Database;
import com.jujin.freeway.db.PoolConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 账号库管理器 — 每账号一个 SQLite 文件（cindy 模式：文件即隔离）。
 *
 * <p>借自 cindy `localDb`：交互态数据（自选/持仓/成交/现金）按账号分文件，
 * 串库在结构上不可能；系统级数据（行情/因子/采集域）留在主库不复制。
 * 连接懒打开 + 进程内缓存（账号数是个位数，WAL per file 开销可忽略）；
 * 进程退出统一关闭（EBUSY 教训：未关闭的句柄会卡住文件删除）。
 *
 * <p>安全：账号 id 直接进文件名，{@link #safeId} 拒绝路径穿越字符
 * （现有 id 由 slug 生成，含中文——中文在 Linux 文件名合法，仅拒 `/ \ ..` 与超长）。
 */
public final class AccountDbManager {

    private static final Logger LOG = LoggerFactory.getLogger(AccountDbManager.class);
    private final Path accountsDir;
    private final Map<String, Database> open = new LinkedHashMap<>();
    private static final ConcurrentHashMap<String, ReentrantLock> ACCOUNT_LOCKS =
        new ConcurrentHashMap<>();

    /**
     * A10：账户级跨实例/跨进程临界区（execute 的读改写/state/delete 共用）。
     * 同 JVM 用 ReentrantLock 避免 FileLock 重叠异常；跨进程用 .locks/{id}.lock。
     */
    public <T> T withAccountLock(String id, Supplier<T> action) {
        String safe = safeId(id);
        String key = accountsDir.toAbsolutePath().normalize() + "|" + safe;
        var jl = ACCOUNT_LOCKS.computeIfAbsent(key, k -> new ReentrantLock());
        jl.lock();
        try {
            Path lockDir = accountsDir.resolve(".locks");
            Files.createDirectories(lockDir);
            Path lockFile = lockDir.resolve(safe + ".lock");
            try (var ch = java.nio.channels.FileChannel.open(lockFile,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.WRITE);
                 var ignored = ch.lock()) {
                return action.get();
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException("账号锁获取失败: " + e.getMessage(), e);
        } finally {
            jl.unlock();
        }
    }

    public AccountDbManager(Path accountsDir) {
        this.accountsDir = accountsDir;
        liftNestedAccountsDir(this.accountsDir);
        renameLocalToDefault(this.accountsDir);
    }

    /**
     * 2026-11-07 修复迁移：DataModule 曾把 DataLayout.accountsDir()（已是 accounts 目录）
     * 按 users 目录语义再拼一层 → 实际文件落在 accounts/accounts/。把嵌套目录的库文件上提一层。
     */
    private void liftNestedAccountsDir(Path dir) {
        Path nested = dir.resolve("accounts");
        if (!Files.isDirectory(nested)) return;
        try {
            boolean moved = false;
            try (var s = Files.list(nested)) {
                for (Path f : s.toList()) {
                    Path target = dir.resolve(f.getFileName());
                    if (!Files.exists(target)) {
                        Files.move(f, target);
                        moved = true;
                    }
                }
            }
            try (var s = Files.list(nested)) {
                if (s.findAny().isEmpty()) Files.deleteIfExists(nested);
            }
            if (moved) LOG.info("账号库目录修复: {}/*.db → {}", nested.getFileName(), dir.getFileName());
        } catch (Exception e) {
            LOG.warn("账号库嵌套目录上提失败（不影响新库创建）: {}", e.getMessage());
        }
    }

    /** 2026-11-07 回退：上一版曾改名 default→local——这里反改名回 default（文件+sidecar）。 */
    private void renameLocalToDefault(Path dir) {
        Path localF = dir.resolve("local.db");
        Path defaultF = dir.resolve("default.db");
        if (!Files.exists(localF) || Files.exists(defaultF)) return;
        try {
            Files.move(localF, defaultF);
            for (String suffix : new String[]{"-wal", "-shm"}) {
                Path o = dir.resolve("local.db" + suffix);
                if (Files.exists(o)) Files.move(o, dir.resolve("default.db" + suffix));
            }
            LOG.info("账号库改名: local.db → default.db");
        } catch (Exception e) {
            LOG.warn("账号库改名失败（不影响功能，default 会新建）: {}", e.getMessage());
        }
    }

    /**
     * 账号库连接（懒打开，缓存复用）。文件不存在则创建（含账号域四表）。
     *
     * @throws IllegalArgumentException id 含路径穿越字符
     */
    public synchronized Database forAccount(String id) {
        String safe = safeId(id);
        Database db = open.get(safe);
        if (db != null) return db;
        try {
            Files.createDirectories(accountsDir);
        } catch (Exception e) {
            throw new IllegalStateException("创建账号库目录失败: " + e.getMessage(), e);
        }
        Path file = accountsDir.resolve(safe + ".db");
        Database d = Database.create(PoolConfig.defaults(
            com.jujin.harness.kernel.DataLayout.sqliteUrl(file), "sa", ""));
        ensureAccountTables(d);
        open.put(safe, d);
        LOG.info("账号库打开: {}（当前缓存 {} 个连接）", file.getFileName(), open.size());
        return d;
    }

    /** 账号库文件是否存在（迁移判据）。 */
    public boolean exists(String id) {
        return Files.isRegularFile(accountsDir.resolve(safeId(id) + ".db"));
    }

    /**
     * 已落盘的账号 id（目录扫描 = 注册表）— 文件名即账号，按创建时间无据可查，
     * 返回文件名字典序；展示排序由 AccountStore 按 created_at 处理。
     */
    public synchronized java.util.List<String> storedIds() {
        var out = new java.util.ArrayList<String>();
        if (!Files.isDirectory(accountsDir)) return out;
        try (var s = Files.list(accountsDir)) {
            for (Path f : s.toList()) {
                String name = f.getFileName().toString();
                if (!name.endsWith(".db")) continue;   // 排除 -wal/-shm
                String id = name.substring(0, name.length() - 3);
                try {
                    out.add(safeId(id));
                } catch (IllegalArgumentException ignored) { }   // 非法文件名不进注册表
            }
        } catch (Exception e) {
            LOG.warn("扫描账号库目录失败: {}", e.getMessage());
        }
        java.util.Collections.sort(out);
        return out;
    }


    /** 关闭并删除账号库文件（删账户用；顺序：先 close 再 delete——EBUSY 教训）。 */
    public synchronized void deleteAccountDb(String id) {
        String safe = safeId(id);
        Database d = open.remove(safe);
        if (d != null) {
            try { d.close(); } catch (Exception ignored) { }
        }
        try {
            Files.deleteIfExists(accountsDir.resolve(safe + ".db"));
            Files.deleteIfExists(accountsDir.resolve(safe + ".db-wal"));
            Files.deleteIfExists(accountsDir.resolve(safe + ".db-shm"));
            LOG.info("账号库已删除: {}", safe);
        } catch (Exception e) {
            LOG.warn("账号库文件删除失败 {}: {}", safe, e.getMessage());
            throw new IllegalStateException("账号库文件删除失败: " + safe + " (" + e.getMessage() + ")", e);
        }
    }

    /** 进程退出统一关闭（RuntimeHook stop 调用）。 */
    public synchronized void closeAll() {
        for (var e : open.entrySet()) {
            try { e.getValue().close(); } catch (Exception ignored) { }
        }
        int n = open.size();
        open.clear();
        if (n > 0) LOG.info("账号库全部关闭（{} 个）", n);
    }

    /** 账号域六表（无 account_id 列——文件即隔离）。account_info = 账户元数据（原 registry.db accounts 行）。 */
    private void ensureAccountTables(Database d) {
        d.execute("""
            CREATE TABLE IF NOT EXISTS account_info (
              id           TEXT PRIMARY KEY,
              name         TEXT NOT NULL,
              invest_style TEXT NOT NULL DEFAULT 'value',
              initial_cash TEXT NOT NULL,
              created_at   TEXT NOT NULL
            )""");
        d.execute("""
            CREATE TABLE IF NOT EXISTS account_watchlist (
              code       TEXT PRIMARY KEY,
              added_at   TEXT NOT NULL
            )""");
        // 自选语境（2026-11：不只记代码，还记为什么关注、什么条件触发复核）
        ensureColumn(d, "account_watchlist", "note", "");
        ensureColumn(d, "account_watchlist", "trigger_condition", "");
        d.execute("""
            CREATE TABLE IF NOT EXISTS portfolio_holdings (
              id         INTEGER PRIMARY KEY AUTOINCREMENT,
              code       TEXT NOT NULL,
              name       TEXT NOT NULL,
              shares     INTEGER NOT NULL,
              cost_basis TEXT NOT NULL,
              created_at TEXT NOT NULL
            )""");
        d.execute("""
            CREATE TABLE IF NOT EXISTS portfolio_trades (
              id         INTEGER PRIMARY KEY AUTOINCREMENT,
              trade_date TEXT NOT NULL,
              code       TEXT NOT NULL,
              name       TEXT NOT NULL,
              decision   TEXT NOT NULL,
              position   INTEGER NOT NULL,
              price      TEXT NOT NULL,
              shares     INTEGER NOT NULL,
              fee        TEXT NOT NULL,
              reason     TEXT NOT NULL DEFAULT '',
              research_decision TEXT NOT NULL DEFAULT '',
              created_at TEXT NOT NULL
            )""");
        ensureColumn(d, "portfolio_trades", "research_decision", "");
        // 价格预警归账户域（原全局 alerts.json）——与自选同库，便于工具面合并与多账户隔离；
        // 独立表而非自选列：诊断闭环会为"不在自选里的代码"建失效条件预警。
        d.execute("""
            CREATE TABLE IF NOT EXISTS account_alerts (
              code       TEXT PRIMARY KEY,
              name       TEXT NOT NULL,
              target     TEXT NOT NULL,
              direction  TEXT NOT NULL,
              triggered  INTEGER NOT NULL DEFAULT 0,
              created_at TEXT NOT NULL
            )""");
        d.execute("""
            CREATE TABLE IF NOT EXISTS account_state (
              key   TEXT PRIMARY KEY,
              value TEXT NOT NULL
            )""");
    }

    /** 幂等加列 — 老账号库已存在同名表时不会走 CREATE 的新定义。 */
    private void ensureColumn(Database d, String table, String column, String defaultValue) {
        try {
            for (var r : d.query("PRAGMA table_info(" + table + ")").list(com.jujin.freeway.db.Row.class)) {
                if (column.equals(r.asString("name"))) return;
            }
            d.execute("ALTER TABLE " + table + " ADD COLUMN " + column
                + " TEXT NOT NULL DEFAULT '" + defaultValue.replace("'", "''") + "'");
        } catch (Exception e) {
            LOG.warn("AccountDbManager: 无法为 {}.{} 加列（继续使用旧结构）: {}",
                table, column, e.getMessage());
        }
    }

    /** id 安全校验 — 文件名直接拼 id，路径穿越字符必须在此拒绝。 */
    static String safeId(String id) {
        String s = id == null || id.isBlank() ? AccountStore.DEFAULT_ID : id.strip();
        if (s.length() > 64 || s.contains("/") || s.contains("\\") || s.contains("\u0000")
                || s.equals(".") || s.equals("..") || s.contains("..")) {
            throw new IllegalArgumentException("非法账号 id: " + id);
        }
        return s;
    }

    /**
     * 同步边界内的唯一 slug 认领（轮次 3 修复 M5：此前 AccountStore 的 exists
     * 检查与 insertAccount 落库之间无锁，并发创建同名账户可产生静默半建账户）。
     * 冲突时加 -a/-b/... 后缀；26 次耗尽返回 null。
     */
    public synchronized String claimUniqueSlug(String base) {
        String id = base;
        int attempt = 0;
        while (exists(id)) {
            id = base + "-" + (char) ('a' + (attempt++ % 26));
            if (attempt > 26) return null;
        }
        return id;
    }
}
