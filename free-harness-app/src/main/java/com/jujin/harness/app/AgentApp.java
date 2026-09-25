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
        Files.writeString(agentDir.resolve("runtime/harness.pid"),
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
        setDefault("freeway.db.url",
            "jdbc:sqlite:" + agentDir + "/store/sqlite/freeway.db"
                + "?journal_mode=WAL&synchronous=NORMAL&busy_timeout=60000");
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

    /** Set a system property only if no existing value in the config cascade. */
    private static void setDefault(String key, String value) {
        if (ConfigBootstrap.resolve(key) == null) {
            System.setProperty(key, value);
        }
    }
}
