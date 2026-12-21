package com.jujin.harness.kernel;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;

/**
 * 数据布局单一真源 — 两层所有权：app 级（机器共享）+ 用户级（per-OS-user）。
 *
 * <p><b>为什么两层</b>：行情库 1.9GB 不应按 OS 用户复制——dzb 和 alice 看到的是
 * 同一个 A 股市场。用户数据（持仓/自选/偏好）则是 per-OS-user 私有的。
 *
 * <pre>
 *   &lt;install&gt;/data/                    # ★ app 级（部署态首选；HARNESS_APP_DIR 强制重定向）
 *   │   ├── market.db                  # 行情/因子/财务/事件/universe/覆盖账本 (1.9GB)
 *   │   ├── documents.db               # web 沉淀知识层
 *   │   ├── experiments.db             # 回测 runs + 验证账本（agent 级实验闭环）
 *   │   ├── memory/                    # agent 记忆（五类型分片 md）— 跨 OS 用户共享
 *   │   └── cache/                     # 新闻/资金流/板块 JSONL 滚动窗口
 *
 *   $HARNESS_DATA_DIR/data/            # ★ app 级 — 部署态次要落点 / 开发态唯一点
 *                                      #   （同构一套文件名；缺省 ~/.free-harness/data）
 *
 *   $HOME/.free-harness/               # 用户级（HARNESS_DATA_DIR 可重定向）
 *   ├── config.json / mcp.json         # 配置（LLM key 等 per-user）
 *   ├── accounts/{id}.db               # 每账号全态（account_info + 交易态；目录即注册表）
 *   ├── sessions/                      # 对话会话落盘（sess_*.json + {userId}.session）
 *   ├── diagnosis/                     # 诊断历史 JSONL + search.db FTS 索引
 *   ├── outputs/                       # 实验产物（可再生）
 *   ├── runtime/                       # 持久运行时状态（boot/水位线/调度/限流）
 *   │                                  # port/pid 放 ephemeralDir（XDG_RUNTIME_DIR 或 runtime/）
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
 * <p>app 级落点见 {@link #appDataDir()}：部署态「有库的一方赢」（安装目录优先，其次
 * 用户池），两处都没库时首启落安装目录（不可写则落用户池）；开发态恒用户池。
 * 选中的目录必须可写——不可写直接启动失败，不静默改道。
 */
public final class DataLayout {

    private DataLayout() {}

    // ── app 级（机器共享）：落点 + 来源 ──────────────────────

    /** 落点来源（对外口径，banner / /api/boot/status 的 {@code source} 取值）。 */
    public static final String SOURCE_OVERRIDE = "override";
    public static final String SOURCE_INSTALL = "install";
    public static final String SOURCE_HOME_POOL = "home-pool";
    public static final String SOURCE_FIRST_RUN_INSTALL = "first-run-install";
    public static final String SOURCE_FIRST_RUN_HOME = "first-run-home";

    /** 目录可写性探针结果（启动自检算一次并快照）。 */
    public enum WriteResult { OK, NOT_WRITABLE, IO_ERROR }

    /** 解析结果：落点 + 来源。启动 banner 与 /api/boot/status 都从这里取。 */
    public record Layout(Path dir, String source) {}

    /**
     * 启动快照缓存（审计 2026-11-18 P2-1）：旧实现每次调用重探 codeSource+文件系统，
     * 与"启动自检一次定死"的文档语义不符——运行中文件系统变化（例如首次建库落盘）
     * 会让不同调用点指向不同目录。可写性同样只探一次。
     *
     * <p>缓存键必须含全部影响解析的输入：{@code HARNESS_APP_DIR}（env+sysprop 覆盖）与
     * {@code HARNESS_DATA_DIR}/{@code harness.data.dir}（用户池经 {@link #dataRoot()} 参与）。
     * 早期版本只含前者——测试用 {@code -Dharness.data.dir} 换沙箱后仍命中旧缓存目录，
     * 写入落到上一个测试的临时目录（MemoryStoreM1Test 实测）。
     */
    private static volatile Layout cachedLayout;
    private static volatile String cachedLayoutKey;

    /**
     * app 数据目录 — 启动自检一次定死（含可写性），后续读写全部走它。
     *
     * <p>决策链（按顺序，命中即停）：
     * <ol>
     *   <li>{@code harness.app.dir} / {@code HARNESS_APP_DIR} 显式设置 → 用它；
     *       不可写 → <b>启动失败</b>（不回落——运维指定了就别偷偷改道）</li>
     *   <li>部署态且 {@code <install>/data/market.db} 是普通文件 → 用它；不可写 → 启动失败</li>
     *   <li>部署态且 {@code $HARNESS_DATA_DIR/data/market.db} 是普通文件 → 用它；
     *       不可写 → 启动失败</li>
     *   <li>部署态且两处都没库（首启）→ {@code <install>/data} 可写 → 用它；
     *       否则 {@code $HARNESS_DATA_DIR/data}（必须可写，否则失败）</li>
     *   <li>开发态（无 JAR / {@code target|build} 下 / {@code .m2/repository} 里）
     *       → {@code $HARNESS_DATA_DIR/data}（缺省 {@code ~/.free-harness/data}；
     *       构建产物会被 mvn clean 清空，1.9GB 行情库永不落 target/）</li>
     * </ol>
     *
     * <p>「有库」只认 {@code market.db} 是普通文件——目录存在不算。
     * 不可写抛 {@link IllegalStateException}（含路径、属主、两条出路），让启动失败。
     */
    public static Path appDataDir() { return layout().dir(); }

    /** 落点来源：{@code override|install|home-pool|first-run-install|first-run-home}。 */
    public static String appDataDirSource() { return layout().source(); }

    private static Layout layout() {
        String key = System.getenv("HARNESS_APP_DIR") + "\u0000"
            + System.getProperty("harness.app.dir") + "\u0000"
            + System.getenv("HARNESS_DATA_DIR") + "\u0000"
            + System.getProperty("harness.data.dir");
        Layout cached = cachedLayout;
        if (cached != null && key.equals(cachedLayoutKey)) return cached;
        Layout resolved = resolveAppDataDir(currentCodeSource());
        cachedLayout = resolved;
        cachedLayoutKey = key;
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

    /** 自检解析（包可见：可测）。不可写 → 抛出让启动失败。 */
    static Layout resolveAppDataDir(Path codeSource) {
        return resolveAppDataDir(codeSource, System.getenv("HARNESS_APP_DIR"));
    }

    /** 测试注入 env 的解析入口；sysprop 与 dataRoot/configDir 一致优先于 env。 */
    static Layout resolveAppDataDir(Path codeSource, String envAppDir) {
        // 1. 显式覆盖最高优先，不因不可写而回落；sysprop 优先于 env。
        String override = System.getProperty("harness.app.dir");
        if (override == null || override.isBlank()) {
            override = envAppDir;
        }
        if (override != null && !override.isBlank()) {
            Path dir = Path.of(override);
            requireWritable(dir, "HARNESS_APP_DIR / harness.app.dir");
            return new Layout(dir, SOURCE_OVERRIDE);
        }

        Path homePool = dataRoot().resolve("data");

        // 5. 开发态：固定用户池（不查可写性，保持既有开发行为）
        if (!isDeployCodeSource(codeSource)) return new Layout(homePool, SOURCE_HOME_POOL);

        Path installData = installDataDir(codeSource);

        // 2. 安装目录自带库 → 它
        if (hasMarketDb(installData)) {
            requireWritable(installData, "安装目录");
            return new Layout(installData, SOURCE_INSTALL);
        }

        // 3. 用户池已有库 → 它（dev 先建好的 1.9GB 池，release 不重采）
        if (hasMarketDb(homePool)) {
            requireWritable(homePool, "HARNESS_DATA_DIR");
            return new Layout(homePool, SOURCE_HOME_POOL);
        }

        // 4. 首启：两处都没库 —— 安装目录可写就自包含，否则落用户池
        if (installData != null && probeWritable(installData) == WriteResult.OK) {
            return new Layout(installData, SOURCE_FIRST_RUN_INSTALL);
        }
        requireWritable(homePool, "HARNESS_DATA_DIR");
        return new Layout(homePool, SOURCE_FIRST_RUN_HOME);
    }

    /**
     * 部署安装目录下的 {@code data/}（无法判定安装目录时返回 null）。
     *
     * <p>P3-A：jar 父目录名为 {@code bin} → 用其父目录（{@code dist/bin/x.jar} →
     * {@code dist/data}）；否则 jar 直接在安装根（{@code /opt/app/x.jar}）→ jar 所在目录。
     */
    static Path installDataDir(Path codeSource) {
        if (codeSource == null) return null;
        Path jarDir = codeSource.getParent();
        if (jarDir == null) return null;
        Path installDir = "bin".equals(fileName(jarDir)) && jarDir.getParent() != null
            ? jarDir.getParent() : jarDir;
        return installDir.resolve("data");
    }

    private static String fileName(Path path) {
        Path name = path.getFileName();
        return name != null ? name.toString() : "";
    }

    /** 「有库」= market.db 是普通文件；目录存在不算。 */
    private static boolean hasMarketDb(Path dir) {
        return dir != null && Files.isRegularFile(dir.resolve("market.db"));
    }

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

    private static void requireWritable(Path dir, String via) {
        WriteResult result = probeWritable(dir);
        if (result == WriteResult.OK) return;
        throw new IllegalStateException(notWritableMessage(dir, via, result));
    }

    /** 启动失败文案：路径 + 属主 + 两条出路（照抄即可操作）。 */
    static String notWritableMessage(Path dir, String via, WriteResult result) {
        String user = System.getProperty("user.name", "?");
        String owner = describeOwner(dir);
        String reason = result == WriteResult.IO_ERROR
            ? "IO_ERROR（创建目录或写探针文件失败）"
            : "NOT_WRITABLE（权限不足 / 只读挂载）";
        return "数据目录不可写：" + dir + "\n"
            + "  来源：" + via + "\n"
            + "  原因：" + reason + "\n"
            + "  属主：" + owner + "；当前用户：" + user + "\n"
            + "  market.db（含 WAL）、experiments.db、memory/、cache/ 都落在这里，必须可写。\n"
            + "  两条出路：\n"
            + "    1) 把目录交给当前用户：sudo chown -R " + user + " " + dir + "\n"
            + "    2) 指定一个可写的 app 数据目录：HARNESS_APP_DIR=<可写目录> bin/free.sh";
    }

    /** POSIX 属主（user:group）；目录不存在时回溯最近的已存在祖先；非 POSIX 返回「未知」。 */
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

    /** 旧 SQLite 目录（迁移引用用——新路径已迁移到 appDataDir/ 和 users/）。 */
    public static Path sqliteDir() { return dataRoot().resolve("store/sqlite"); }

    // ── 用户级 ──────────────────────────────────────────────

    /** 布局模式：老用户沿用 {@code ~/.free-harness}，新装走 XDG 规范默认。 */
    public enum LayoutMode {
        /** 老用户（检测到 {@code ~/.free-harness}）或显式 {@code HARNESS_DATA_DIR}：沿用旧布局。 */
        LEGACY,
        /** 新装：data/config/logs 全部走 XDG 规范目录。 */
        XDG
    }

    /** 旧布局目录名（存在且是目录即判定为老用户）。 */
    static Path legacyDir(String userHome) { return Path.of(userHome).resolve(".free-harness"); }

    private static volatile LayoutMode cachedMode;
    private static volatile String cachedModeKey;

    /**
     * 布局模式（启动快照一次）。
     *
     * <p><b>为什么 legacy 检测优先于"环境里恰好有 XDG_DATA_HOME"</b>：桌面发行版常导出这类
     * 变量。若按"XDG 优先"，老用户一升级就被指向空目录，看起来像"数据全丢了"——而 2GB 行情库
     * 不会自己搬过去。所以只有显式 {@code HARNESS_DATA_DIR} 能盖过 legacy 检测；被动存在的
     * XDG 变量不搬家。
     *
     * <p>显式 {@code HARNESS_DATA_DIR} 也归入 LEGACY：用户自己选了路径，config/logs 就跟随
     * 该数据根（与第 1 步行为一致），不因"新机器"改投 XDG 默认目录。
     */
    public static LayoutMode layoutMode() {
        String prop = System.getProperty("harness.data.dir");
        String env = System.getenv("HARNESS_DATA_DIR");
        String home = System.getProperty("user.home");
        String key = prop + "\u0000" + env + "\u0000" + home;
        LayoutMode cached = cachedMode;
        if (cached != null && key.equals(cachedModeKey)) return cached;
        LayoutMode resolved = resolveLayoutMode(prop, env, legacyDir(home));
        cachedMode = resolved;
        cachedModeKey = key;
        return resolved;
    }

    /** 对外口径：{@code legacy | xdg}（/api/boot/status 与启动 banner 共用）。 */
    public static String layoutModeName() {
        return layoutMode() == LayoutMode.LEGACY ? "legacy" : "xdg";
    }

    /** 纯函数（可测）：显式覆盖 → LEGACY；{@code ~/.free-harness} 存在且是目录 → LEGACY；否则 XDG。 */
    static LayoutMode resolveLayoutMode(String prop, String env, Path legacyDir) {
        if (prop != null && !prop.isBlank()) return LayoutMode.LEGACY;
        if (env != null && !env.isBlank()) return LayoutMode.LEGACY;
        return Files.isDirectory(legacyDir) ? LayoutMode.LEGACY : LayoutMode.XDG;
    }

    /**
     * 用户数据根（per-OS-user 私有；accounts/sessions/diagnosis/outputs/profiles/users）。
     *
     * <p>优先级（命中即停）：
     * <ol>
     *   <li>{@code harness.data.dir}（sysprop）/ {@code HARNESS_DATA_DIR}（env）——显式意图</li>
     *   <li>{@code ~/.free-harness} 存在且是目录 —— <b>老用户沿用旧布局</b>（先于 XDG 检测：
     *       被动存在的 {@code XDG_DATA_HOME} 不得把老用户指向空目录）</li>
     *   <li>{@code ${XDG_DATA_HOME:-$HOME/.local/share}/free-harness} —— 新装</li>
     * </ol>
     */
    public static Path dataRoot() {
        return resolveDataRoot(System.getProperty("harness.data.dir"),
            System.getenv("HARNESS_DATA_DIR"), System.getenv("XDG_DATA_HOME"),
            System.getProperty("user.home"));
    }

    /** 纯函数（可测）：数据根解析（userHome 同时决定 legacy 检测与 XDG 默认值）。 */
    static Path resolveDataRoot(String prop, String env, String xdgDataHome, String userHome) {
        if (prop != null && !prop.isBlank()) return Path.of(prop);
        if (env != null && !env.isBlank()) return Path.of(env);
        Path legacy = legacyDir(userHome);
        if (Files.isDirectory(legacy)) return legacy;
        Path base = xdgDataHome != null && !xdgDataHome.isBlank()
            ? Path.of(xdgDataHome) : Path.of(userHome).resolve(".local/share");
        return base.resolve("free-harness");
    }

    /**
     * 配置目录（config.json / mcp.json）—— 与 {@link #dataRoot()} 同一条原则：
     * **显式覆盖优先，环境被动导出不生效**。
     * <ol>
     *   <li>{@code harness.config.dir} / {@code HARNESS_CONFIG_DIR} 显式设置 → 用它（永远最高）</li>
     *   <li>legacy（老用户）→ 用户数据根：{@code ~/.free-harness/config.json} 就在那儿</li>
     *   <li>新装（xdg）→ {@code ${XDG_CONFIG_HOME:-$HOME/.config}/free-harness}</li>
     * </ol>
     *
     * <p><b>为什么 legacy 下忽略被动存在的 {@code XDG_CONFIG_HOME}</b>：桌面发行版常导出它，
     * 若在 legacy 下也认，老用户的 config 会被引导到 {@code ~/.config/free-harness/}，而 key
     * 实际在 {@code ~/.free-harness/} —— 表现就是"我的 API key 丢了"。这与数据根上避免的是
     * 同一类事故。要单独挪 config 请用显式 {@code HARNESS_CONFIG_DIR}。
     */
    public static Path configDir() {
        return resolveConfigDir(System.getProperty("harness.config.dir"),
            System.getenv("HARNESS_CONFIG_DIR"), System.getenv("XDG_CONFIG_HOME"),
            System.getProperty("user.home"), dataRoot(), layoutMode());
    }

    /** 纯函数（可测）：配置目录解析。 */
    static Path resolveConfigDir(String prop, String env, String xdgConfigHome, String userHome,
                                 Path dataRoot, LayoutMode mode) {
        if (prop != null && !prop.isBlank()) return Path.of(prop);
        if (env != null && !env.isBlank()) return Path.of(env);
        if (mode == LayoutMode.LEGACY) return dataRoot;
        Path base = xdgConfigHome != null && !xdgConfigHome.isBlank()
            ? Path.of(xdgConfigHome) : Path.of(userHome).resolve(".config");
        return base.resolve("free-harness");
    }

    public static Path configJson() { return configDir().resolve("config.json"); }

    /** TOML 配置（存在即优先生效，见 {@code ConfigFile.resolve}）。 */
    public static Path configToml() { return configDir().resolve("config.toml"); }

    public static Path mcpJson() { return configDir().resolve("mcp.json"); }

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

    /**
     * 审计账本目录（append-only，跨重启保留）：审批决策等安全相关事实。
     * 与 {@code logs/} 分开——日志可轮转/清理，审计不可。
     */
    public static Path auditDir() { return dataRoot().resolve("audit"); }

    /** 自定义因子/DSL 资产（draft/validations/usage/archive）。 */
    public static Path factorsDir() { return dataRoot().resolve("factors"); }

    /** 策略规格（StrategySpec）版本化持久化目录：strategies/{id}/vN.json + tombstones.jsonl。 */
    public static Path strategiesDir() { return dataRoot().resolve("strategies"); }

    /** 实验产物（可再生）。 */
    public static Path outputsDir() { return dataRoot().resolve("outputs"); }

    /** DuckDB 分析层（Parquet 分区 + manifest，只读派生副本；scripts/analytics_export.py 生成）。 */
    public static Path analyticsDir() { return appDataDir().resolve("analytics").resolve("v1"); }

    /**
     * 持久运行时状态目录（**跨重启必须保留**）：boot.json、backfill/（水位线+进度）、
     * tencent_rate_limit.json、heartbeat.json、data_full_pass.date、scheduler 状态。
     *
     * <p>易失的 {@code http.port} / {@code app.pid} 走 {@link #ephemeralDir()}，不要写这里。
     */
    public static Path runtimeDir() { return dataRoot().resolve("runtime"); }

    // ── 易失目录（port/pid）：跨重启无需保留 ──────────────────

    /** 易失目录来源（对外口径）：显式覆盖。 */
    public static final String SOURCE_EPHEMERAL_OVERRIDE = "override";
    /** 易失目录来源：XDG_RUNTIME_DIR（tmpfs，登录会话级）。 */
    public static final String SOURCE_EPHEMERAL_XDG = "xdg-runtime";
    /** 易失目录来源：回落到 {@link #runtimeDir()}（cron/ssh 无 XDG 会话的常见情形）。 */
    public static final String SOURCE_EPHEMERAL_FALLBACK = "runtime-fallback";

    private static volatile Layout cachedEphemeral;
    private static volatile String cachedEphemeralKey;

    /**
     * 易失目录 — 只放 {@code http.port} / {@code app.pid} 这类"重启即失效"的文件。
     *
     * <p>优先级（命中即停）：
     * <ol>
     *   <li>{@code HARNESS_RUNTIME_DIR} / {@code harness.runtime.dir} 显式设置 → 用它；
     *       不可写 → <b>启动失败</b>（与 {@code HARNESS_APP_DIR} 同款语义，不静默回落）</li>
     *   <li>{@code XDG_RUNTIME_DIR} 存在且可写 → {@code $XDG_RUNTIME_DIR/free-harness}（0700）</li>
     *   <li>都没有 → {@link #runtimeDir()}（保持旧行为）</li>
     * </ol>
     */
    public static Path ephemeralDir() { return ephemeralLayout().dir(); }

    /** 易失目录来源：{@code override|xdg-runtime|runtime-fallback}。 */
    public static String ephemeralDirSource() { return ephemeralLayout().source(); }

    private static Layout ephemeralLayout() {
        String prop = System.getProperty("harness.runtime.dir");
        String env = System.getenv("HARNESS_RUNTIME_DIR");
        String xdg = System.getenv("XDG_RUNTIME_DIR");
        // 缓存键含全部输入（回落分支还依赖 dataRoot，见下两段）
        String key = prop + "\u0000" + env + "\u0000" + xdg + "\u0000"
            + System.getProperty("harness.data.dir") + "\u0000"
            + System.getenv("HARNESS_DATA_DIR") + "\u0000"
            + System.getenv("XDG_DATA_HOME") + "\u0000"
            + System.getProperty("user.home");
        Layout cached = cachedEphemeral;
        if (cached != null && key.equals(cachedEphemeralKey)) return cached;
        Layout resolved = resolveEphemeralDir(prop, env, xdg);
        cachedEphemeral = resolved;
        cachedEphemeralKey = key;
        return resolved;
    }

    /** 纯函数（除建目录/探可写外无副作用；包可见：可测）。 */
    static Layout resolveEphemeralDir(String prop, String envOverride, String xdgRuntime) {
        String override = envOverride != null && !envOverride.isBlank() ? envOverride
            : (prop != null && !prop.isBlank() ? prop : null);
        if (override != null) {
            Path dir = Path.of(override);
            requireWritable(dir, "HARNESS_RUNTIME_DIR");   // 不可写 → 抛，不回落
            makePrivate(dir);
            return new Layout(dir, SOURCE_EPHEMERAL_OVERRIDE);
        }
        if (xdgRuntime != null && !xdgRuntime.isBlank()) {
            Path base = Path.of(xdgRuntime);
            // 只认"已存在且可写"的 XDG 会话目录（不替它创建）
            if (Files.isDirectory(base) && probeWritable(base) == WriteResult.OK) {
                Path dir = base.resolve("free-harness");
                try {
                    Files.createDirectories(dir);
                } catch (IOException e) {
                    throw new IllegalStateException(
                        "无法创建易失运行时目录 " + dir + ": " + e.getMessage() + "（来源 XDG_RUNTIME_DIR）", e);
                }
                makePrivate(dir);
                return new Layout(dir, SOURCE_EPHEMERAL_XDG);
            }
        }
        return new Layout(runtimeDir(), SOURCE_EPHEMERAL_FALLBACK);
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

    /**
     * 日志目录 —— 与 {@link #configDir()} 同一条原则（显式 > legacy > XDG）：
     * <ol>
     *   <li>{@code harness.log.dir} / {@code HARNESS_LOG_DIR} 显式设置 → 用它</li>
     *   <li>legacy → {@code <用户数据根>/logs}</li>
     *   <li>新装（xdg）→ {@code ${XDG_STATE_HOME:-$HOME/.local/state}/free-harness/logs}</li>
     * </ol>
     */
    public static Path logsDir() {
        return resolveLogsDir(System.getProperty("harness.log.dir"),
            System.getenv("HARNESS_LOG_DIR"), System.getenv("XDG_STATE_HOME"),
            System.getProperty("user.home"), dataRoot(), layoutMode());
    }

    /** 纯函数（可测）：日志目录解析。 */
    static Path resolveLogsDir(String prop, String env, String xdgStateHome, String userHome,
                               Path dataRoot, LayoutMode mode) {
        if (prop != null && !prop.isBlank()) return Path.of(prop);
        if (env != null && !env.isBlank()) return Path.of(env);
        if (mode == LayoutMode.LEGACY) return dataRoot.resolve("logs");
        Path base = xdgStateHome != null && !xdgStateHome.isBlank()
            ? Path.of(xdgStateHome) : Path.of(userHome).resolve(".local/state");
        return base.resolve("free-harness").resolve("logs");
    }

    /**
     * legacy 模式下的一致性告警：<b>只提示，不搬迁</b>。
     *
     * <p>防的是极少数用户此刻已被 #82 引导到 {@code ~/.config/free-harness/config.json}：
     * 数据根没有 config、XDG 目录里却有 → 启动时打一条 WARN 让人自己确认用哪一份。
     *
     * @return 告警文案；无需告警返回 null
     */
    public static String configShadowWarning() {
        if (layoutMode() != LayoutMode.LEGACY) return null;
        // 当前数据根已有任一格式的配置 → 不存在“配置丢了”的歧义
        if (Files.exists(configJson()) || Files.exists(configToml())) return null;
        String xdgConfigHome = System.getenv("XDG_CONFIG_HOME");
        String userHome = System.getProperty("user.home");
        String jsonShadow = shadowWarning(dataRoot(), configJson(),
            xdgConfigFile(xdgConfigHome, userHome));
        if (jsonShadow != null) return jsonShadow;
        return shadowWarning(dataRoot(), configJson(),
            xdgConfigFile(xdgConfigHome, userHome).resolveSibling("config.toml"));
    }

    /** 纯函数（可测）：legacy 数据根缺 config、XDG 目录里却有 → 返回提示文案。 */
    static String shadowWarning(Path dataRoot, Path currentConfigJson, Path xdgConfigJson) {
        if (Files.exists(currentConfigJson)) return null;
        if (!Files.exists(xdgConfigJson)) return null;
        return "检测到 " + xdgConfigJson + "，但当前使用旧布局（" + dataRoot
            + "）。为避免密钥\"消失\"，请手动确认用哪一份；本程序不会自动搬迁。";
    }

    /** XDG 规范下的 config.json 位置（仅供 {@link #shadowWarning} 比对）。 */
    static Path xdgConfigFile(String xdgConfigHome, String userHome) {
        Path base = xdgConfigHome != null && !xdgConfigHome.isBlank()
            ? Path.of(xdgConfigHome) : Path.of(userHome).resolve(".config");
        return base.resolve("free-harness").resolve("config.json");
    }

    /**
     * 启动时确保用户级三目录存在：数据根、config（0700，含 LLM key）、logs。
     * 失败抛 {@link IllegalStateException}（启动失败，不静默降级）。
     */
    public static void ensureLayoutDirs() {
        try {
            Files.createDirectories(dataRoot());
            Path cfg = configDir();
            // 0700 只作用于**新建**的 config 目录：老用户那里 config == 数据根（~/.free-harness），
            // 不能因为升级就把既有目录的权限改掉。
            boolean existed = Files.isDirectory(cfg);
            Files.createDirectories(cfg);
            if (!existed) makePrivate(cfg);
            Files.createDirectories(logsDir());
        } catch (IOException e) {
            throw new IllegalStateException("无法创建用户级目录（data/config/logs）: "
                + e.getMessage(), e);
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
     *
     * <p>先复制到同一目录的 {@code .migrating} 暂存文件，WAL 先发布、主库最后
     * 原子 rename；中途崩溃时目标主库不会出现半份，下次启动可安全重试。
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
