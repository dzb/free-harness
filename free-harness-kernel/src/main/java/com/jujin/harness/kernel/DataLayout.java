package com.jujin.harness.kernel;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;

/**
 * 目录布局单一真源 — HOME / APP_DIR / DATA_DIR 三段。
 *
 * <pre>
 *   ~/.free-harness/                    # ★ HOME（用户级，固定；测试用 -Dharness.home 沙箱）
 *   ├── config.toml / config.json / mcp.json
 *   ├── logs/                           # 应用日志
 *   ├── runtime/                        # http.port / app.pid / boot.json / 水位线 / 调度状态…
 *   ├── accounts/ sessions/ diagnosis/ profiles/ outputs/ notes/ thesis/
 *   └── audit/ factors/ strategies/ …
 *
 *   &lt;APP_DIR&gt;/data/                     # ★ DATA_DIR 默认值（HARNESS_DATA_DIR 可覆盖为任意目录本体）
 *   ├── market.db  experiments.db       # 行情/因子/财务/实验等市场类数据
 *   ├── memory/  cache/  analytics/     # agent 记忆 / 公共缓存 / DuckDB 分析层
 * </pre>
 *
 * <p><b>APP_DIR 探测（不可配置）</b>：
 * <ul>
 *   <li>部署态（jar 不在构建目录 / Maven 仓库）→ 安装根：jar 在 {@code bin/} 下取 {@code bin/} 的父目录，
 *       否则取 jar 所在目录；</li>
 *   <li>开发态（classes 目录 / {@code target|build} 下的 jar / {@code .m2} 依赖 jar）→ 仓库主根：
 *       沿 codeSource 向上找 {@code .git} 或 {@code jeno.ws.toml}；{@code .git} 是文件
 *       （git worktree / submodule）时解析 {@code gitdir:}，指回主仓库根。</li>
 * </ul>
 *
 * <p><b>DATA_DIR 解析</b>：{@code -Dharness.data.dir} &gt; {@code HARNESS_DATA_DIR} &gt;
 * {@code <APP_DIR>/data}。它就是目录本体（{@code market.db} 直接放在里面）。
 *
 * <p>旧布局（XDG / 旧 HARNESS_DATA_DIR 语义 / 旧 HOME 池）的一次性收编见 {@link LayoutMigration}。
 */
public final class DataLayout {

    private DataLayout() {}

    /** 用户级固定 HOME 目录名（位于 OS 用户主目录下）。 */
    public static final String HOME_DIR_NAME = ".free-harness";

    // ── DATA_DIR 来源（对外口径：/api/boot/status.layout.dataSource 与启动 banner）──

    /** 显式覆盖：-Dharness.data.dir 或 HARNESS_DATA_DIR。 */
    public static final String SOURCE_OVERRIDE = "override";
    /** 默认：<APP_DIR>/data。 */
    public static final String SOURCE_APP_DIR = "app-dir";

    // ── APP_DIR 来源（探测结果，不可配置）──

    /** 部署态：jar 安装根。 */
    public static final String APP_SOURCE_INSTALL = "install";
    /** 开发态：仓库主根（git worktree 解析回主仓库）。 */
    public static final String APP_SOURCE_DEV = "dev";

    /** 解析结果：落点 + 来源。 */
    public record Layout(Path dir, String source) {}

    /** APP_DIR 探测结果。 */
    public record AppLayout(Path dir, String source) {}

    // ═══════════════════════════ HOME ═══════════════════════════

    private static volatile Path cachedHome;
    private static volatile String cachedHomeKey;

    /**
     * HOME = {@code ~/.free-harness}（固定，per-OS-user，不可配置）。
     *
     * <p>测试/嵌入式沙箱用 sysprop {@code harness.home} 覆盖（无 env——不是用户配置面）。
     */
    public static Path homeDir() {
        String prop = System.getProperty("harness.home");
        String userHome = System.getProperty("user.home");
        String key = prop + "\u0000" + userHome;
        Path cached = cachedHome;
        if (cached != null && key.equals(cachedHomeKey)) return cached;
        Path resolved = resolveHome(prop, userHome);
        cachedHome = resolved;
        cachedHomeKey = key;
        return resolved;
    }

    /** 纯函数（可测）：HOME 解析。 */
    static Path resolveHome(String prop, String userHome) {
        if (prop != null && !prop.isBlank()) return Path.of(prop).toAbsolutePath().normalize();
        return Path.of(userHome).resolve(HOME_DIR_NAME).toAbsolutePath().normalize();
    }

    // ═══════════════════════ APP_DIR（探测）═══════════════════════

    private static volatile AppLayout cachedApp;
    private static volatile String cachedAppKey;

    /** 探测出的应用根目录（部署=安装根；开发=仓库主根）。 */
    public static Path appDir() { return appLayout().dir(); }

    /** APP_DIR 来源：{@code install} | {@code dev}。 */
    public static String appDirSource() { return appLayout().source(); }

    private static AppLayout appLayout() {
        Path codeSource = currentCodeSource();
        String cwd = System.getProperty("user.dir");
        String key = codeSource + "\u0000" + cwd;
        AppLayout cached = cachedApp;
        if (cached != null && key.equals(cachedAppKey)) return cached;
        AppLayout resolved = resolveAppLayout(codeSource,
            cwd == null || cwd.isBlank() ? null : Path.of(cwd));
        cachedApp = resolved;
        cachedAppKey = key;
        return resolved;
    }

    /** 本类所在的 codeSource（jar 路径或 classes 目录）；取不到返回 null。 */
    private static Path currentCodeSource() {
        try {
            return Path.of(DataLayout.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI());
        } catch (Exception e) {
            return null;
        }
    }

    /** 纯函数（可测）：APP_DIR 探测。 */
    static AppLayout resolveAppLayout(Path codeSource, Path cwd) {
        if (isDeployCodeSource(codeSource)) {
            return new AppLayout(installRoot(codeSource), APP_SOURCE_INSTALL);
        }
        Path root = findRepoRoot(codeSource);
        if (root == null) root = findRepoRoot(cwd);
        if (root == null && cwd != null) root = cwd.toAbsolutePath().normalize();
        if (root == null) {
            root = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        }
        return new AppLayout(root, APP_SOURCE_DEV);
    }

    /** 部署态安装根：jar 在 {@code bin/} 下 → bin 的父目录；否则 jar 所在目录。 */
    static Path installRoot(Path jar) {
        Path abs = jar.toAbsolutePath().normalize();
        Path dir = abs.getParent();
        if (dir == null) return abs;
        Path name = dir.getFileName();
        if (name != null && name.toString().equalsIgnoreCase("bin") && dir.getParent() != null) {
            return dir.getParent();
        }
        return dir;
    }

    /**
     * 部署态 codeSource：是 JAR，且既不在构建目录（target/build 段）下，
     * 也不在 Maven 本地仓库（{@code .m2/repository} 等）里。
     */
    static boolean isDeployCodeSource(Path codeSource) {
        return codeSource != null && codeSource.getFileName() != null
            && codeSource.getFileName().toString().endsWith(".jar")
            && !isBuildDir(codeSource)
            && !isMavenRepo(codeSource);
    }

    /** Maven 本地仓库哨兵 — 路径含 {@code .m2/repository} 段即依赖 jar，不是安装产物。 */
    static boolean isMavenRepo(Path path) {
        String s = path.toString().replace('\\', '/');
        return s.contains("/.m2/repository/") || s.contains("/repository/org/")
            || s.contains("/repository/com/");
    }

    /** 构建产物目录哨兵 — 路径任一段名为 target/build（Maven/Gradle）= 开发模式。 */
    static boolean isBuildDir(Path path) {
        for (Path part : path) {
            String name = part.toString();
            if (name.equals("target") || name.equals("build")) return true;
        }
        return false;
    }

    /**
     * 开发态仓库主根：从 start 向上找 {@code .git}（目录或文件）或 {@code jeno.ws.toml}。
     *
     * <p>{@code .git} 是文件时（git worktree / submodule）解析 {@code gitdir:} 行，
     * 主仓库根 = 该 gitdir 路径中 {@code .git} 目录的父目录（worktree 共用主仓库数据）。
     */
    static Path findRepoRoot(Path start) {
        if (start == null) return null;
        Path p = start.toAbsolutePath().normalize();
        if (Files.isRegularFile(p)) p = p.getParent();
        while (p != null) {
            Path dotGit = p.resolve(".git");
            if (Files.isDirectory(dotGit)) return p;
            if (Files.isRegularFile(dotGit)) {
                Path main = mainRootFromGitFile(p, dotGit);
                return main != null ? main : p;
            }
            if (Files.isRegularFile(p.resolve("jeno.ws.toml"))) return p;
            p = p.getParent();
        }
        return null;
    }

    /** 解析 worktree/submodule 的 {@code .git} 文件 → 主仓库根；无法解析返回 null。 */
    static Path mainRootFromGitFile(Path worktreeRoot, Path gitFile) {
        try {
            for (String line : Files.readAllLines(gitFile)) {
                if (!line.regionMatches(true, 0, "gitdir:", 0, 7)) continue;
                String raw = line.substring(7).trim();
                if (raw.isEmpty()) return null;
                Path gitdir = Path.of(raw);
                if (!gitdir.isAbsolute()) gitdir = worktreeRoot.resolve(gitdir);
                gitdir = gitdir.toAbsolutePath().normalize();
                for (Path q = gitdir; q != null; q = q.getParent()) {
                    Path n = q.getFileName();
                    if (n != null && n.toString().equals(".git")) return q.getParent();
                }
                return null;
            }
        } catch (Exception ignored) {
            // 读不了 .git 文件 → 当作普通目录根
        }
        return null;
    }

    // ═══════════════════════════ DATA_DIR ═══════════════════════════

    private static volatile Layout cachedData;
    private static volatile String cachedDataKey;

    /**
     * DATA_DIR — 市场类数据目录（market.db / experiments.db / memory / cache / analytics）。
     *
     * <p>解析：{@code -Dharness.data.dir} &gt; {@code HARNESS_DATA_DIR} &gt; {@code <APP_DIR>/data}。
     * 它就是目录本体，{@code market.db} 直接放在里面（不再拼 {@code /data}）。
     */
    public static Path dataDir() { return dataLayout().dir(); }

    /** DATA_DIR 来源：{@code override}（显式）| {@code app-dir}（默认 <APP_DIR>/data）。 */
    public static String dataDirSource() { return dataLayout().source(); }

    /** DATA_DIR 是否由显式覆盖（sysprop / env）指定。 */
    public static boolean dataDirExplicit() { return SOURCE_OVERRIDE.equals(dataDirSource()); }

    private static Layout dataLayout() {
        String prop = System.getProperty("harness.data.dir");
        String env = System.getenv("HARNESS_DATA_DIR");
        Path app = appDir();
        String key = prop + "\u0000" + env + "\u0000" + app;
        Layout cached = cachedData;
        if (cached != null && key.equals(cachedDataKey)) return cached;
        Layout resolved = resolveDataDir(prop, env, app);
        cachedData = resolved;
        cachedDataKey = key;
        return resolved;
    }

    /** 纯函数（可测）：DATA_DIR 解析。 */
    static Layout resolveDataDir(String prop, String env, Path appDir) {
        String explicit = prop != null && !prop.isBlank() ? prop
            : (env != null && !env.isBlank() ? env : null);
        if (explicit != null) {
            return new Layout(Path.of(explicit).toAbsolutePath().normalize(), SOURCE_OVERRIDE);
        }
        return new Layout(appDir.resolve("data"), SOURCE_APP_DIR);
    }

    // ── DATA_DIR 下的市场类数据 ──────────────────────────────

    /** 行情主库 market.db（DATA_DIR 本体）。 */
    public static Path marketDb() { return dataDir().resolve("market.db"); }

    /** 实验库（回测 runs + 假设验证账本）。 */
    public static Path experimentsDb() { return dataDir().resolve("experiments.db"); }

    /** agent 记忆分片目录（五类型 .md 分片）。 */
    public static Path memoryDir() { return dataDir().resolve("memory"); }

    /** 公共缓存（新闻/资金流/板块 JSONL 滚动窗口）。 */
    public static Path cacheDir() { return dataDir().resolve("cache"); }

    /** DuckDB 分析层（Parquet 分区 + manifest，只读派生副本；scripts/analytics_export.py 生成）。 */
    public static Path analyticsDir() { return dataDir().resolve("analytics").resolve("v1"); }

    /** 旧 SQLite 目录（迁移引用用）。 */
    public static Path sqliteDir() { return homeDir().resolve("store/sqlite"); }

    // ═══════════════════════ HOME 下的用户级目录 ═══════════════════════

    /** 配置目录 = HOME（config.toml / config.json / mcp.json 直接放 HOME 下）。 */
    public static Path configDir() { return homeDir(); }

    public static Path configJson() { return homeDir().resolve("config.json"); }

    /** TOML 配置（存在即优先生效，见 {@code ConfigFile.resolve}）。 */
    public static Path configToml() { return homeDir().resolve("config.toml"); }

    public static Path mcpJson() { return homeDir().resolve("mcp.json"); }

    /** 旧用户注册库路径（仅迁移引用）。 */
    public static Path userDb() { return homeDir().resolve("users/registry.db"); }

    /** 每账号库目录（目录即注册表）。 */
    public static Path accountsDir() { return homeDir().resolve("accounts"); }

    /** 对话会话落盘目录（sess_*.json + {userId}.session）。 */
    public static Path sessionsDir() { return homeDir().resolve("sessions"); }

    /** 用户画像目录（{userId}.json）。 */
    public static Path profilesDir() { return homeDir().resolve("profiles"); }

    /** 诊断历史/记忆 JSONL。 */
    public static Path diagnosisDir() { return homeDir().resolve("diagnosis"); }

    /** 诊断 FTS 派生索引（JSONL 是真源，索引可重建）。 */
    public static Path diagnosisIndexDb() { return diagnosisDir().resolve("search.db"); }

    /** 审计账本目录（append-only，跨重启保留）。 */
    public static Path auditDir() { return homeDir().resolve("audit"); }

    /** 自定义因子/DSL 资产（draft/validations/usage/archive）。 */
    public static Path factorsDir() { return homeDir().resolve("factors"); }

    /** 策略规格（StrategySpec）版本化持久化目录。 */
    public static Path strategiesDir() { return homeDir().resolve("strategies"); }

    /** 实验产物（可再生）。 */
    public static Path outputsDir() { return homeDir().resolve("outputs"); }

    /** 持久运行时状态目录（boot.json / 水位线 / 限流状态 / 调度状态；http.port、app.pid 也在 runtime/）。 */
    public static Path runtimeDir() { return homeDir().resolve("runtime"); }

    /** 应用日志目录。 */
    public static Path logsDir() { return homeDir().resolve("logs"); }

    /**
     * 启动时确保 HOME 及其固定子目录存在（HOME / logs / runtime），并校验 DATA_DIR 可写。
     * 失败抛 {@link IllegalStateException}（启动失败，不静默降级）。
     */
    public static void ensureLayoutDirs() {
        try {
            Path home = homeDir();
            boolean existed = Files.isDirectory(home);
            Files.createDirectories(home);
            if (!existed) makePrivate(home);
            Files.createDirectories(logsDir());
            Files.createDirectories(runtimeDir());
        } catch (IOException e) {
            throw new IllegalStateException("无法创建用户级目录（HOME/logs/runtime）: "
                + e.getMessage(), e);
        }
        Path data = dataDir();
        WriteResult probe = probeWritable(data);
        if (probe != WriteResult.OK) {
            throw new IllegalStateException(notWritableMessage(data,
                dataDirExplicit() ? "HARNESS_DATA_DIR" : "<APP_DIR>/data（可用 HARNESS_DATA_DIR 指定）",
                probe));
        }
    }

    /** 目录权限收紧到 0700（非 POSIX 文件系统忽略）。 */
    private static void makePrivate(Path dir) {
        try {
            Files.setPosixFilePermissions(dir,
                java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException | IOException ignored) {
            // 非 POSIX（Windows）或权限设置不支持：保留默认权限
        }
    }

    /** 目录可写性探针结果（启动自检算一次并快照）。 */
    public enum WriteResult { OK, NOT_WRITABLE, IO_ERROR }

    /**
     * 可写性探针：建目录 + 写探针文件 + 删除。
     *
     * <p>不用 {@code Files.isWritable} 当唯一判据——root 下它恒为 true，
     * 只读挂载与 ACL 也会给出乐观答案；真写一次才作数。
     */
    static WriteResult probeWritable(Path dir) {
        if (dir == null) return WriteResult.IO_ERROR;
        try {
            Files.createDirectories(dir);
            Path probe = Files.createTempFile(dir, ".harness-write-probe", ".tmp");
            try {
                Files.deleteIfExists(probe);
            } catch (IOException ignored) {
                // 探测文件删不掉不影响结论：能创建就能写
            }
            return WriteResult.OK;
        } catch (AccessDeniedException e) {
            return WriteResult.NOT_WRITABLE;
        } catch (SecurityException e) {
            return WriteResult.NOT_WRITABLE;
        } catch (java.nio.file.ReadOnlyFileSystemException e) {
            // 只读文件系统（如 jrt:/、只读挂载）显式归不可写；该异常 message 常为 null，
            // 不能依赖下面的字符串判定。
            return WriteResult.NOT_WRITABLE;
        } catch (FileSystemException e) {
            // 只读挂载（Read-only file system）归不可写，其余 IO 故障归 IO_ERROR
            return String.valueOf(e.getMessage()).toLowerCase().contains("read-only")
                ? WriteResult.NOT_WRITABLE : WriteResult.IO_ERROR;
        } catch (IOException e) {
            return WriteResult.IO_ERROR;
        }
    }

    /** 启动失败文案：路径 + 属主 + 平台对应的出路。 */
    static String notWritableMessage(Path dir, String via, WriteResult result) {
        String user = System.getProperty("user.name", "?");
        String owner = describeOwner(dir);
        String reason = result == WriteResult.IO_ERROR
            ? "IO_ERROR（创建目录或写探针文件失败）"
            : "NOT_WRITABLE（权限不足 / 只读挂载）";
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        String routes = windows
            ? "  两条出路：\n"
                + "    1) 确认目录未被只读/占用，或换一个有写权限的位置\n"
                + "    2) 指定行情数据目录：HARNESS_DATA_DIR=<可写目录>\n"
            : "  两条出路：\n"
                + "    1) 把目录交给当前用户：sudo chown -R " + user + " " + dir + "\n"
                + "    2) 指定行情数据目录：HARNESS_DATA_DIR=<可写目录>\n";
        return "数据目录不可写：" + dir + "\n"
            + "  来源：" + via + "\n"
            + "  原因：" + reason + "\n"
            + "  属主：" + owner + "；当前用户：" + user + "\n"
            + "  market.db（含 WAL）、experiments.db、memory/、cache/、analytics/ 都落在这里，必须可写。\n"
            + routes;
    }

    /** 目录属主（user:group）；目录不存在时回溯最近的已存在祖先；非 POSIX 返回「未知」。 */
    private static String describeOwner(Path dir) {
        Path probe = dir;
        while (probe != null && !Files.exists(probe)) probe = probe.getParent();
        if (probe == null) return "未知";
        try {
            String user = Files.getOwner(probe).getName();
            String group = "";
            var view = Files.getFileAttributeView(probe, PosixFileAttributeView.class);
            if (view != null) {
                try {
                    group = ":" + view.readAttributes().group().getName();
                } catch (IOException ignored) {
                    // 取不到组名不影响主信息
                }
            }
            return user + group + (probe.equals(dir) ? "" : "（" + probe + " 的属主）");
        } catch (Exception e) {
            return "未知";
        }
    }

    /** SQLite 连接参数单一口径（WAL/NORMAL/busy_timeout）— 各库连接串由此拼出。 */
    public static String sqliteUrl(Path dbFile) {
        return "jdbc:sqlite:" + dbFile + "?journal_mode=WAL&synchronous=NORMAL&busy_timeout=60000";
    }

    // ── 迁移辅助 ────────────────────────────────────────────

    /** 把已复制文件刷到盘，确保 rename 前 WAL 与主库都真正落盘。 */
    private static void force(Path file) throws IOException {
        try (var ch = java.nio.channels.FileChannel.open(
                file, java.nio.file.StandardOpenOption.WRITE)) {
            ch.force(true);
        }
    }

    /**
     * 单文件迁移：旧路径存在且新路径不存在 → 移动。SQLite 库必须连同
     * {@code -wal}/{@code -shm} 一起搬：只 move 主文件会丢掉 WAL 中已提交的行。
     */
    public static boolean migrateFile(Path from, Path to) {
        if (!Files.exists(from) || Files.exists(to)) return false;
        Path tmp = to.resolveSibling(to.getFileName() + ".migrating");
        try {
            Files.createDirectories(to.getParent());
            if (!from.getFileName().toString().endsWith(".db")) {
                Files.move(from, to);
                return true;
            }
            Files.copy(from, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            force(tmp);
            // 目标主库不存在时遗留的 sidecar 不可用（没有主库的 WAL 无意义），先清掉
            for (String suffix : new String[]{"-wal", "-shm"}) {
                Files.deleteIfExists(to.resolveSibling(to.getFileName() + suffix));
            }
            for (String suffix : new String[]{"-wal", "-shm"}) {
                Path side = from.resolveSibling(from.getFileName() + suffix);
                if (Files.exists(side)) {
                    Path targetSide = to.resolveSibling(to.getFileName() + suffix);
                    Files.copy(side, targetSide,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    force(targetSide);
                }
            }
            try {
                Files.move(tmp, to, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, to);
            }
        } catch (Exception e) {
            // 本次复制出来的目标文件不保留，源库和 WAL 原样保留供下次重试。
            try {
                Files.deleteIfExists(tmp);
                if (!Files.exists(to)) {
                    for (String suffix : new String[]{"-wal", "-shm"}) {
                        Files.deleteIfExists(to.resolveSibling(to.getFileName() + suffix));
                    }
                }
            } catch (Exception ignored) { }
            throw new IllegalStateException("迁移失败 " + from + " → " + to + ": " + e.getMessage(), e);
        }
        // 目标已完整；源文件清理失败不影响迁移结果，也不回滚（回滚反而会丢数据）。
        try {
            Files.deleteIfExists(from);
            for (String suffix : new String[]{"-wal", "-shm"}) {
                Files.deleteIfExists(from.resolveSibling(from.getFileName() + suffix));
            }
        } catch (Exception ignored) {
            // 旧文件留在原处不影响使用，下次启动因目标已存在而跳过。
        }
        return true;
    }

    /** 目录迁移：递归移动（含子目录与文件）。 */
    public static boolean migrateDir(Path from, Path to) {
        try {
            if (Files.isDirectory(from) && !Files.exists(to)) {
                Files.createDirectories(to.getParent());
                Files.move(from, to);
                return true;
            }
        } catch (Exception e) {
            throw new IllegalStateException("目录迁移失败 " + from + " → " + to + ": " + e.getMessage(), e);
        }
        return false;
    }
}
