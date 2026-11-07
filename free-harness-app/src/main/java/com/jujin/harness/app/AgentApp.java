package com.jujin.harness.app;

import com.jujin.harness.analysis.AnalysisModule;
import com.jujin.harness.data.DataModule;
import com.jujin.harness.scheduler.SchedulerModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.db.DbModule;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.http.HttpServer;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.nio.file.Files;
import java.nio.file.Path;

public final class AgentApp {

    public static void main(String[] args) throws Exception {
        var agentDir = Path.of(System.getProperty("user.home"), ".free-harness");

        // Ensure runtime directories (sqlite-jdbc cannot create missing parents —
        // without store/sqlite the pool fails with SQLITE_CANTOPEN on first boot)
        Files.createDirectories(agentDir.resolve("logs"));
        Files.createDirectories(agentDir.resolve("runtime"));
        Files.createDirectories(agentDir.resolve("store/sqlite"));

        // Write PID file
        com.jujin.harness.data.AtomicWrite.write(
            agentDir.resolve("runtime/harness.pid"),
            String.valueOf(ProcessHandle.current().pid()));

        // Register shutdown hook to delete PID file + discovered port
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { Files.deleteIfExists(agentDir.resolve("runtime/harness.pid")); }
            catch (Exception ignored) {}
            try { Files.deleteIfExists(agentDir.resolve("runtime/http.port")); }
            catch (Exception ignored) {}
        }));

        // V3: 存储引擎换 SQLite（单文件 + WAL）。H2 旧库保留在 store/h2/ 作只读备份。
        // journal_mode/synchronous/busy_timeout 经 URL 属性在每次连接建立时应用；
        // busy_timeout 吸收并发写者的短暂锁冲突（各 store 写路径另有用户态锁串行化）。
        // 2026-11-06: freeway.db 改名 harness.db；2026-11-07: 拆库 + layout 迁移。
        renameLegacyDb(agentDir.resolve("store/sqlite"));
        if (com.jujin.harness.data.db.DatabaseSplitMigration.needed(
                com.jujin.harness.data.DataLayout.sqliteDir())) {
            com.jujin.harness.data.db.DatabaseSplitMigration.run(
                com.jujin.harness.data.DataLayout.sqliteDir());
        }
        // layout 迁移：旧路径文件/目录 → 新 DataLayout 路径
        migrateLayout();

        setDefault("freeway.db.url",
            "jdbc:sqlite:" + com.jujin.harness.data.DataLayout.marketDb()
                + "?journal_mode=WAL&synchronous=NORMAL&busy_timeout=60000&foreign_keys=ON");
        setDefault("freeway.db.username", "sa");
        setDefault("freeway.db.password", "");
        // HTTP 默认随机端口（port=0 由 OS 分配 ephemeral），仍可经 cascade 指定固定端口；
        // 实际端口落盘 runtime/http.port 供 CLI/前端/脚本发现。
        setDefault("freeway.http.server.port", "0");

        var app = FreewayApp.create(
            new AppModule(),
            new DbModule(),
            new DataModule(),
            new AnalysisModule(),
            new SchedulerModule(),
            new FlowModule(),
            new HttpModule()
        )
            // 配置由应用自行装配（framework cascade + config.json + API key 补全）；
            // CLI 参数经配置的 CLI tier 进链，不走 builder（builder args 会被预置 config 取代）。
            .config(AgentConfigLoader.load(AgentApp.class.getClassLoader(), args))
            .autoDiscovery(false)
            .start();

        // 实际端口（随机分配时由 OS 决定）落盘供 CLI/前端/脚本发现
        int port = app.get(HttpServer.class).port();
        Files.writeString(agentDir.resolve("runtime/http.port"), String.valueOf(port));

        System.out.println("Freeway Harness started on http://localhost:" + port);
        // 启动横幅：LLM key 经应用符号链解析（含 DEEPSEEK 回退与 FREEWAY_ 变体）
        var llmKey = app.get(SymbolSource.class).resolve("LLM_API_KEY", null);
        System.out.println("  LLM: " +
            (llmKey != null && !llmKey.isBlank() ? "enabled" : "disabled"));
    }

    /**
     * 存量库迁移：harness.db 不存在且 freeway.db 存在 → 整组改名（含 WAL/SHM）。
     * 在容器启动前执行（连接建立前文件必须就位）；迁移后旧名不再保留（改名而非复制，
     * 避免双库并存导致旧数据被误读为最新）。
     */
    private static void renameLegacyDb(Path storeDir) {
        var newDb = storeDir.resolve("harness.db");
        var oldDb = storeDir.resolve("freeway.db");
        if (java.nio.file.Files.exists(newDb) || !java.nio.file.Files.exists(oldDb)) return;
        try {
            java.nio.file.Files.move(oldDb, newDb);
            for (String suffix : new String[]{"-wal", "-shm"}) {
                var oldSide = storeDir.resolve("freeway.db" + suffix);
                if (java.nio.file.Files.exists(oldSide))
                    java.nio.file.Files.move(oldSide, storeDir.resolve("harness.db" + suffix));
            }
            System.out.println("数据库已迁移: freeway.db → harness.db");
        } catch (Exception e) {
            throw new IllegalStateException(
                "数据库迁移失败（freeway.db → harness.db）: " + e.getMessage()
                    + " — 请手动改名或恢复备份", e);
        }
    }

    /**
     * layout 迁移 — 旧路径（store/sqlite/、market/、store/diagnosis/）→ 新 DataLayout 路径。
     * 幂等：新路径已存在则跳过。
     */
    private static void migrateLayout() {
        var dl = com.jujin.harness.data.DataLayout.class;
        var root = com.jujin.harness.data.DataLayout.dataRoot();
        var appData = com.jujin.harness.data.DataLayout.appDataDir();
        boolean moved = false;

        // market.db: store/sqlite/market.db → appDataDir/market.db
        moved |= com.jujin.harness.data.DataLayout.migrateFile(
            root.resolve("store/sqlite/market.db"),
            com.jujin.harness.data.DataLayout.marketDb());

        // registry.db: store/sqlite/registry.db → users/registry.db
        moved |= com.jujin.harness.data.DataLayout.migrateFile(
            root.resolve("store/sqlite/registry.db"),
            com.jujin.harness.data.DataLayout.userDb());

        // accounts/: store/sqlite/accounts/ → users/accounts/
        moved |= com.jujin.harness.data.DataLayout.migrateDir(
            root.resolve("store/sqlite/accounts"),
            com.jujin.harness.data.DataLayout.accountsDir());

        // market/ 缓存: → appDataDir/cache/
        moved |= com.jujin.harness.data.DataLayout.migrateDir(
            root.resolve("market"),
            com.jujin.harness.data.DataLayout.cacheDir());

        // store/diagnosis/: → diagnosis/
        moved |= com.jujin.harness.data.DataLayout.migrateDir(
            root.resolve("store/diagnosis"),
            com.jujin.harness.data.DataLayout.diagnosisDir());

        // shared/memory/: → appDataDir/memory/
        moved |= com.jujin.harness.data.DataLayout.migrateDir(
            root.resolve("shared/memory"),
            com.jujin.harness.data.DataLayout.memoryDir());

        if (moved) System.out.println("数据目录已迁移到新 layout");
    }

    /** Set a system property only if no existing value in the config cascade. */
    private static void setDefault(String key, String value) {
        if (ConfigBootstrap.resolve(key) == null) {
            System.setProperty(key, value);
        }
    }
}
