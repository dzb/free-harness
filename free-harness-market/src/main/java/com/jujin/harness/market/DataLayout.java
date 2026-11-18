package com.jujin.harness.market;
import com.jujin.harness.market.migration.RegistryAbsorbMigration;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 数据布局单一真源 — 两层所有权：app 级（机器共享）+ 用户级（per-OS-user）。
 *
 * <p><b>为什么两层</b>：行情库 1.9GB 不应按 OS 用户复制——dzb 和 alice 看到的是
 * 同一个 A 股市场。用户数据（持仓/自选/偏好）则是 per-OS-user 私有的。
 *
 * <pre>
 *   &lt;install&gt;/data/                    # ★ app 级（机器共享；HARNESS_APP_DIR 强制重定向）
 *   │   ├── market.db                  # 行情/因子/财务/事件/universe/覆盖账本 (1.9GB)
 *   │   ├── documents.db               # web 沉淀知识层
 *   │   ├── experiments.db             # 回测 runs + 验证账本（agent 级实验闭环）
 *   │   ├── backups/                   # fundamentals 等派生备份（可再生）
 *   │   ├── memory/                    # agent 记忆（五类型分片 md）— 跨 OS 用户共享
 *   │   └── cache/                     # 新闻/资金流/板块 JSONL 滚动窗口
 *
 *   $HOME/.free-harness/               # 用户级（HARNESS_DATA_DIR 可重定向）
 *   ├── config.json / mcp.json         # 配置（LLM key 等 per-user）
 *   ├── accounts/{id}.db               # 每账号全态（account_info + 交易态；目录即注册表）
 *   ├── sessions/                      # 对话会话落盘（sess_*.json + {userId}.session）
 *   ├── diagnosis/                     # 诊断历史 JSONL + search.db FTS 索引
 *   ├── outputs/                       # 实验产物（可再生）
 *   ├── runtime/                       # port/pid/progress/限流状态（易失）
 *   └── logs/
 * </pre>
 *
 * <p>判据：**所有权 + 可再生性**——
 * <ul>
 *   <li>app 级 = 公共/机器共享（行情库重采代价高但可再生成；agent 认知不可再生但
 *       跨账户共享——一个 agent 服务所有 OS 用户）</li>
 *   <li>用户级 = per-OS-user 私有（持仓真金白银；config 含 LLM key）</li>
 * </ul>
 *
 * <p>单机单用户部署时两个目录都在 $HOME 下（缺省行为不变）；多 OS 用户时
 * 设 {@code HARNESS_APP_DIR=/opt/free-harness/data} 一次，所有用户共享行情库。
 */
public final class DataLayout {

    private DataLayout() {}

    // ── app 级（机器共享）────────────────────────────────────

    /**
     * app 数据目录 — 启动自检设置路径变量（一次定死，后续读写全部走它）：
     * dev/release 同机共用一份数据，自包含默认保持。
     *
     * <p>解析顺序（谁有数据谁赢，天然收敛——有数据的一方持续被选中，不存在摇摆）：
     * <ol>
     *   <li>{@code HARNESS_APP_DIR} / {@code harness.app.dir} 显式覆盖（最高优先级，
     *       运维重定向用——不再探查目录状态）</li>
     *   <li>部署态且 {@code <install>/data/market.db} 存在 → 用它（自包含：
     *       拷贝安装目录 = 程序 + 数据一起走）</li>
     *   <li>{@code $HARNESS_DATA_DIR/data/market.db} 存在 → 用它（共享/用户池——
     *       开发固定池与"同机 dev 已建池"兼容场景合并为同一条探测规则；
     *       构建产物会被 mvn clean 清空，1.9GB 行情库永不落 target/）</li>
     *   <li>兜底 → 部署态 {@code <install>/data}（全新安装自包含初始化）；
     *       开发态 {@code $HARNESS_DATA_DIR/data}</li>
     * </ol>
     */
    /** 启动快照缓存（审计 2026-11-18 P2-1）：旧实现每次调用重探 codeSource+文件系统，
     *  与"启动自检一次定死"的文档语义不符——运行中文件系统变化（首次建库、备份落盘）
     *  会让不同调用点指向不同目录。
     *
     *  <p>缓存键必须含全部影响解析的输入：{@code HARNESS_APP_DIR}（env+sysprop 覆盖）与
     *  {@code HARNESS_DATA_DIR}/{@code harness.data.dir}（兜底池经 {@link #dataRoot()} 参与）。
     *  早期版本只含前者——测试用 {@code -Dharness.data.dir} 换沙箱后仍命中旧缓存目录，
     *  写入落到上一个测试的临时目录（MemoryStoreM1Test 实测）。 */
    private static volatile Path cachedAppDataDir;
    private static volatile String cachedAppDataDirKey;

    public static Path appDataDir() {
        String env = System.getenv("HARNESS_APP_DIR");
        String prop = System.getProperty("harness.app.dir");
        String key = env + "\u0000" + prop + "\u0000"
            + System.getenv("HARNESS_DATA_DIR") + "\u0000"
            + System.getProperty("harness.data.dir");
        Path cached = cachedAppDataDir;
        if (cached != null && key.equals(cachedAppDataDirKey)) return cached;
        Path resolved;
        if (env != null && !env.isBlank()) {
            resolved = Path.of(env);
        } else if (prop != null && !prop.isBlank()) {
            resolved = Path.of(prop);
        } else {
            // 2-4. 启动自检（首次调用后快照定死——探查语义与启动自检一致）
            try {
                resolved = resolveAppDataDir(Path.of(DataLayout.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI()));
            } catch (Exception e) {
                resolved = resolveAppDataDir(null);
            }
        }
        cachedAppDataDir = resolved;
        cachedAppDataDirKey = key;
        return resolved;
    }

    /** 自检解析（包可见：可测）。 */
    static Path resolveAppDataDir(Path codeSource) {
        Path userPool = dataRoot().resolve("data");
        boolean deploy = isDeployCodeSource(codeSource);
        Path installData = deploy ? installDataDir(codeSource) : null;

        // 2. 自包含部署优先 — 安装目录里有数据就是这里
        if (hasMarketDb(installData)) return installData;

        // 3. 共享/用户池 — 开发固定池与已建池兼容场景同一条规则
        if (hasMarketDb(userPool)) return userPool;

        // 4. 兜底：全新安装自包含；开发态固定池
        return installData != null ? installData : userPool;
    }

    /** 部署安装目录下的 data/（无法判定安装目录时返回 null）。 */
    private static Path installDataDir(Path codeSource) {
        var binDir = codeSource.getParent();                            // .../bin/
        var installDir = binDir != null ? binDir.getParent() : null;    // .../free-harness/
        return installDir != null ? installDir.resolve("data") : null;
    }

    private static boolean hasMarketDb(Path dir) {
        return dir != null && Files.isRegularFile(dir.resolve("market.db"));
    }

    /**
     * 部署态 codeSource：是 JAR，且既不在构建目录（target/build 段）下，
     * 也不在 Maven 本地仓库（{@code .m2/repository}）里。
     *
     * <p>后者是 2026-11-18 修的真实缺陷：从 .m2 依赖 jar 加载时（模块间测试、
     * {@code java -cp} 拼接依赖），旧判定只排除 target/build，于是把
     * {@code ~/.m2/repository/.../free-harness-market.jar} 当成"安装目录里的程序"，
     * 推导出 {@code ~/.m2/repository/com/jujin8/freeway/free-harness-market/data}
     * 作为 app 数据目录——写盘落到 Maven 仓库（MemoryStoreM1Test 搬模块后实测暴露）。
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

    /** 公共库（行情/因子/财务/事件/universe/data_coverage/documents）— 1.9GB，只此一份。 */
    public static Path marketDb() { return appDataDir().resolve("market.db"); }

    /** 实验库（回测 runs + 假设验证账本）— agent 级，跨 OS 用户共享。 */
    public static Path experimentsDb() { return appDataDir().resolve("experiments.db"); }

    /** agent 记忆分片目录（五类型 .md 分片）— 跨 OS 用户共享。 */
    public static Path memoryDir() { return appDataDir().resolve("memory"); }

    /** 公共缓存（新闻/资金流/板块 JSONL 滚动窗口）。 */
    public static Path cacheDir() { return appDataDir().resolve("cache"); }

    /** 派生数据备份（fundamentals 快照等，可再生 — 跟随 market.db 的所有权）。 */
    public static Path backupsDir() { return appDataDir().resolve("backups"); }

    /** 旧 SQLite 目录（迁移引用用——新路径已迁移到 appDataDir/ 和 users/）。 */
    public static Path sqliteDir() { return dataRoot().resolve("store/sqlite"); }

    // ── 用户级 ──────────────────────────────────────────────

    /** 用户数据根（per-OS-user 私有）。 */
    public static Path dataRoot() {
        String env = System.getenv("HARNESS_DATA_DIR");
        String prop = System.getProperty("harness.data.dir");
        String root = prop != null && !prop.isBlank() ? prop
            : env != null && !env.isBlank() ? env
            : System.getProperty("user.home") + "/.free-harness";
        return Path.of(root);
    }

    public static Path configJson() { return dataRoot().resolve("config.json"); }

    public static Path mcpJson() { return dataRoot().resolve("mcp.json"); }

    /**
     * 旧用户注册库路径（仅迁移引用 — 2026-11-07 registry.db 已取消：
     * accounts 行并入 accounts/{id}.db 的 account_info 表，验证账本/回测 runs
     * 并入 experiments.db，诊断 FTS 由 JSONL 重建）。存量文件由
     * {@code RegistryAbsorbMigration} 分发后改名 .absorbed.bak。
     */
    public static Path userDb() { return dataRoot().resolve("users/registry.db"); }

    /** 每账号库目录（目录即注册表）。 */
    public static Path accountsDir() { return dataRoot().resolve("accounts"); }

    /** 对话会话落盘目录（sess_*.json + {userId}.session；原名 chat/）。 */
    public static Path sessionsDir() { return dataRoot().resolve("sessions"); }

    /** 用户画像目录（{userId}.json）。 */
    public static Path profilesDir() { return dataRoot().resolve("profiles"); }

    /** 诊断历史/记忆 JSONL。 */
    public static Path diagnosisDir() { return dataRoot().resolve("diagnosis"); }

    /** 诊断 FTS 派生索引（JSONL 是真源，索引可重建 — 与真源同目录同所有权）。 */
    public static Path diagnosisIndexDb() { return diagnosisDir().resolve("search.db"); }

    /** 实验产物（可再生）。 */
    public static Path outputsDir() { return dataRoot().resolve("outputs"); }

    /** 运行时（port/pid/progress，易失）。 */
    public static Path runtimeDir() { return dataRoot().resolve("runtime"); }

    public static Path logsDir() { return dataRoot().resolve("logs"); }

    /** SQLite 连接参数单一口径（WAL/NORMAL/busy_timeout）— 各库连接串由此拼出。 */
    public static String sqliteUrl(Path dbFile) {
        return "jdbc:sqlite:" + dbFile + "?journal_mode=WAL&synchronous=NORMAL&busy_timeout=60000";
    }

    // ── 迁移辅助 ────────────────────────────────────────────

    /** 单文件迁移：旧路径存在且新路径不存在 → 移动。返回是否移动了。 */
    public static boolean migrateFile(Path from, Path to) {
        try {
            if (Files.exists(from) && !Files.exists(to)) {
                Files.createDirectories(to.getParent());
                Files.move(from, to);
                return true;
            }
        } catch (Exception e) {
            throw new IllegalStateException("迁移失败 " + from + " → " + to + ": " + e.getMessage(), e);
        }
        return false;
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
