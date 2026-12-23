package com.jujin.harness.app;
import com.jujin.harness.market.migration.DatabaseSplitMigration;
import com.jujin.harness.market.migration.RegistryAbsorbMigration;

import com.jujin.harness.app.backtest.BacktestModule;
import com.jujin.harness.app.diagnosis.DiagnosisModule;
import com.jujin.harness.app.ops.AdminAuth;
import com.jujin.harness.app.ops.OpsModule;
import com.jujin.harness.app.portfolio.PortfolioModule;
import com.jujin.harness.kernel.DataLayout;
import com.jujin.harness.market.DataModule;
import com.jujin.harness.app.scheduler.SchedulerModule;
import com.jujin.freeway.boot.AppRuntime;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.http.HttpServer;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.nio.file.Files;
import java.nio.file.Path;

public final class AgentApp {

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "acp".equals(args[0])) {
            com.jujin.harness.app.acp.AcpMain.run(
                java.util.Arrays.copyOfRange(args, 1, args.length));
            return;
        }
        start(args, true);
    }

    /** 启动容器；http=false 时跳过 HTTP 模块、端口文件与启动打印（ACP stdio 用）。 */
    public static AppRuntime start(String[] args, boolean http) throws Exception {
        var dl = DataLayout.class;

        // ── 目录布局收编（幂等，必须先于下面依赖 HOME/DATA_DIR 路径的迁移）──
        // ① 旧 HARNESS_DATA_DIR 语义（旧用户根）拆成 HOME + DATA_DIR
        // ② 旧 XDG 布局 → HOME（仅 HOME 为空时） ③ 旧 HOME 数据池 → DATA_DIR
        com.jujin.harness.kernel.LayoutMigration.run();

        // ── 存量迁移（freeway.db → harness.db → 拆库 → registry 吸收）──
        // 注意顺序：目录迁移必须先于 initDataDirs（否则新目录先建出来，migrateDir
        // 的"目标不存在"守卫永不触发，旧数据搬不过去）
        renameLegacyDb(DataLayout.sqliteDir());
        if (com.jujin.harness.market.migration.DatabaseSplitMigration.needed(DataLayout.sqliteDir())) {
            com.jujin.harness.market.migration.DatabaseSplitMigration.run(DataLayout.sqliteDir());
        }
        migrateLayout();
        initDataDirs();
        // registry.db 取消：accounts 行并入账号库 account_info，实验数据并入 experiments.db
        com.jujin.harness.market.migration.RegistryAbsorbMigration.run();

        // ── 首启让路闸（docs/first-run.md §6）──
        // boot.json 未 ready 时，全市场自动任务（首次自举 / 启动自愈 / warmup 全量 K 线补齐）
        // 让位给 /setup 的快速模式；ready 后由 BackgroundBackfillService 接管全量。
        // 否则全新库启动时这些任务会占住单飞的 DataBackfillService 数小时，
        // 「开始准备」永远 409（2026-11-19 首启实测）。
        com.jujin.harness.market.collector.FirstRunGate.setPending(!bootReady());

        // ── 数据库/端口默认值 ──
        // 审计 2026-11-19 F2：默认值不再写全局系统属性（会泄漏进 JVM 生命周期，
        // 同进程后续容器/测试继承污染）——改由 AppConfigLoader 的最低优先级
        // AppDefaultsProvider tier 兜底（sysprop/env/文件/config.json 全未配置时生效）。

        var modules = new java.util.ArrayList<ModuleEx>();
        // 门面（错误映射/健康/静态前端/metrics）+ 按域拆分的装配单元（S1）
        modules.add(new AppModule());
        modules.add(new com.jujin.harness.app.chat.ChatModule());
        modules.add(new com.jujin.harness.app.profile.ProfileModule());
        modules.add(new com.jujin.harness.app.web.EventStreamModule());
        modules.add(new DbModule());
        modules.add(new DataModule());
        // 基础设施（web 检索 / MCP 外部工具 / 长期记忆）——与行情无关，独立模块
        modules.add(new com.jujin.harness.infra.InfraModule());
        // 分析域按关注点拆三块：诊断编排 / 回测评分 / 账户组合 / 运维观测
        modules.add(new DiagnosisModule());
        modules.add(new BacktestModule());
        modules.add(new PortfolioModule());
        modules.add(new OpsModule());
        // 首启引导：/api/boot/* + 预置自选 seed（docs/first-run.md）
        modules.add(new com.jujin.harness.app.boot.BootModule());
        modules.add(new SchedulerModule());
        modules.add(new FlowModule());
        if (http) modules.add(new HttpModule());

        var app = FreewayApp.create(modules.toArray(new ModuleEx[0]))
            .config(AppConfigLoader.load(AgentApp.class.getClassLoader(), args))
            .autoDiscovery(false)
            .start();

        if (!http) {
            // ACP stdio：不起 HTTP、不写端口文件；目录仍确保存在。
            DataLayout.ensureLayoutDirs();
            return app;
        }
        int port = app.get(HttpServer.class).port();
        // A16：非 loopback 绑定必须被看见——管理端点（DataPack / MCP）能换市场库、
        // 能登记会启动外部进程的 server；默认绑定 127.0.0.1，一旦显式改 host 就告警。
        String bindHost = app.get(HttpServer.class).host();
        AdminAuth adminAuth = app.get(AdminAuth.class);
        String bindFailure = bindFailureFor(bindHost, adminAuth);
        if (bindFailure != null) {
            try {
                app.close();
            } catch (Exception closeErr) {
                org.slf4j.LoggerFactory.getLogger(AgentApp.class)
                    .warn("fail-fast 关闭应用失败: {}", closeErr.getMessage());
            }
            throw new IllegalStateException(bindFailure);
        }
        boolean tokenConfigured = adminAuth != null && adminAuth.configured();
        String exposureWarning = AdminAuth.exposureWarning(bindHost, tokenConfigured);
        if (exposureWarning != null) {
            org.slf4j.LoggerFactory.getLogger(AgentApp.class).warn(exposureWarning);
        }
        // freeway 2.0.0 agentic API：运行时描述交付（F2 AgentView / 编码 agent 观测面）
        app.get(RuntimeInfoService.class).attachRuntime(app);
        // 易失（重启即失效）：落 HOME/runtime（DataLayout.runtimeDir()）
        java.nio.file.Path portFile = DataLayout.runtimeDir().resolve("http.port");
        Files.createDirectories(portFile.getParent());
        Files.writeString(portFile, String.valueOf(port));

        System.out.println("Freeway Harness started on http://localhost:" + port);
        // HOME（~/.free-harness，固定）及其 logs/runtime 确保存在，并校验 DATA_DIR 可写
        DataLayout.ensureLayoutDirs();
        System.out.println("  数据布局: " + layoutBanner());
        // 数据路径一次定死 — 打印来源便于确认落点（HOME 固定 / APP_DIR 探测 / DATA_DIR 可配）
        System.out.println("  data: home=" + DataLayout.homeDir()
            + " | app=" + DataLayout.appDir() + " (" + DataLayout.appDirSource() + ")"
            + " | data=" + DataLayout.dataDir() + " (" + DataLayout.dataDirSource() + ")");
        var llmKey = app.get(SymbolSource.class).resolve("LLM_API_KEY", null);
        System.out.println("  LLM: " +
            (llmKey != null && !llmKey.isBlank() ? "enabled" : "disabled"));
        return app;
    }

    /** boot.json 是否已完成首启（缺失/损坏一律视为未完成 → 让路）。 */
    private static boolean bootReady() {
        try {
            var state = com.jujin.harness.app.boot.BootState.load(
                com.jujin.harness.app.boot.BootstrapService.defaultStateFile());
            return "ready".equals(state.stage);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 首次启动初始化 — 创建完整目录树。幂等（已存在则跳过）。
     *
     * <p>调用本方法后，以下目录/文件保证存在：
     * <pre>
     *   &lt;install&gt;/data/market.db     # app 级公共库（由 ensureTables 建表）
     *   &lt;install&gt;/data/memory/        # agent 记忆
     *   &lt;install&gt;/data/cache/         # 公共缓存
     *   $DATA/accounts/{id}.db        # 每账号全态（account_info + 交易态，无注册表）
     *   $DATA/sessions/               # 对话会话落盘
     *   $DATA/experiments.db          # agent 级实验库（回测 runs + 验证账本）
     *   $DATA/diagnosis/              # 诊断历史 JSONL + search.db FTS 索引
     *   $DATA/runtime/                # 运行时（port/pid/限流状态）
     *   $DATA/logs/                   # 日志
     *   $DATA/outputs/                # 实验产物
     * </pre>
     */
    private static void initDataDirs() {
        // 先走启动自检：HOME/logs/runtime 创建 + DATA_DIR 可写校验（不可写给出 HARNESS_DATA_DIR 出路）
        DataLayout.ensureLayoutDirs();
        // DATA_DIR（市场类数据：market.db / experiments.db / memory / cache / analytics）
        mk(DataLayout.dataDir());
        mk(DataLayout.cacheDir());
        mk(DataLayout.memoryDir());
        // HOME（用户级：~/.free-harness）
        mk(DataLayout.homeDir());
        mk(DataLayout.runtimeDir());
        mk(DataLayout.logsDir());
        mk(DataLayout.outputsDir());
        mk(DataLayout.diagnosisDir());
        mk(DataLayout.sessionsDir());
        mk(DataLayout.accountsDir());
    }

    private static void mk(Path dir) {
        try {
            Files.createDirectories(dir);
            // 审计 2026-11-18 P2-2：目录收紧 700——数据目录含 API key（config.json）、
            // 持仓流水（accounts/）、会话记录（sessions/），默认 umask 755 在多 OS
            // 用户机器上可被同机其他用户读取。非 POSIX 文件系统静默跳过。
            try {
                var view = Files.getFileAttributeView(dir,
                    java.nio.file.attribute.PosixFileAttributeView.class);
                if (view != null) view.setPermissions(
                    java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
            } catch (UnsupportedOperationException | java.io.IOException ignored) { }
        } catch (Exception e) {
            throw new IllegalStateException("无法创建目录 " + dir + ": " + e.getMessage(), e);
        }
    }

    /** 存量库迁移：freeway.db → harness.db（2026-11-06）。 */
    private static void renameLegacyDb(Path storeDir) {
        var newDb = storeDir.resolve("harness.db");
        var oldDb = storeDir.resolve("freeway.db");
        if (Files.exists(newDb) || !Files.exists(oldDb)) return;
        try {
            Files.move(oldDb, newDb);
            for (String suffix : new String[]{"-wal", "-shm"}) {
                var oldSide = storeDir.resolve("freeway.db" + suffix);
                if (Files.exists(oldSide))
                    Files.move(oldSide, storeDir.resolve("harness.db" + suffix));
            }
            System.out.println("数据库已迁移: freeway.db → harness.db");
        } catch (Exception e) {
            throw new IllegalStateException(
                "数据库迁移失败（freeway.db → harness.db）: " + e.getMessage()
                    + " — 请检查磁盘空间与权限，手动改名后重试", e);
        }
    }

    /** layout 迁移 — 旧路径 → 新 DataLayout 路径（幂等）。 */
    private static void migrateLayout() {
        var root = DataLayout.homeDir();
        boolean moved = false;
        moved |= DataLayout.migrateFile(
            root.resolve("store/sqlite/market.db"), DataLayout.marketDb());
        // dev 旧池（数据池认领制之前 dev 落 shared/）收编进认领结果
        moved |= DataLayout.migrateFile(
            root.resolve("shared/market.db"), DataLayout.marketDb());
        moved |= DataLayout.migrateFile(
            root.resolve("shared/experiments.db"), DataLayout.experimentsDb());
        moved |= DataLayout.migrateDir(
            root.resolve("shared/cache"), DataLayout.cacheDir());
        moved |= DataLayout.migrateFile(
            root.resolve("store/sqlite/registry.db"), DataLayout.userDb());
        // 账号库三代路径 → dataRoot/accounts/（2026-11-07 摊平，users/ 层取消）
        moved |= DataLayout.migrateDir(
            root.resolve("store/sqlite/accounts"), DataLayout.accountsDir());
        moved |= DataLayout.migrateDir(
            root.resolve("users/accounts"), DataLayout.accountsDir());
        // 会话落盘 → sessions/（2026-11-07 改名，ChatSessionStore 原硬编码 users/chat）
        moved |= DataLayout.migrateDir(
            root.resolve("users/chat"), DataLayout.sessionsDir());
        moved |= DataLayout.migrateDir(
            root.resolve("chat"), DataLayout.sessionsDir());
        // 用户画像 → dataRoot/profiles/（原 store/profiles 遗留路径）
        moved |= DataLayout.migrateDir(
            root.resolve("store/profiles"), DataLayout.profilesDir());
        moved |= DataLayout.migrateDir(
            root.resolve("market"), DataLayout.cacheDir());
        moved |= DataLayout.migrateDir(
            root.resolve("store/diagnosis"), DataLayout.diagnosisDir());
        moved |= DataLayout.migrateDir(
            root.resolve("shared/memory"), DataLayout.memoryDir());
        if (moved) System.out.println("数据目录已迁移到新 layout");
    }

    /**
     * 启动 banner 的布局口径：HOME 固定 ~/.free-harness；APP_DIR 探测（安装根 / 仓库主根）；
     * DATA_DIR = HARNESS_DATA_DIR 或 &lt;APP_DIR&gt;/data。运维据此确认落点。
     */
    private static String layoutBanner() {
        return "HOME=" + DataLayout.homeDir()
            + " | APP_DIR=" + DataLayout.appDir() + " (" + DataLayout.appDirSource() + ")"
            + " | DATA_DIR=" + DataLayout.dataDir() + " (" + DataLayout.dataDirSource() + ")";
    }


    /** 绑定鉴权判定：以 AdminAuth bean 的 configured() 为准（完整级联 -D/env/config.json）。 */
    static String bindFailureFor(String bindHost, AdminAuth adminAuth) {
        boolean configured = adminAuth != null && adminAuth.configured();
        return AdminAuth.bindAuthFailure(bindHost, configured ? "configured" : null);
    }
}
