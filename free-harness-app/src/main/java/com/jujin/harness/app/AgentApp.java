package com.jujin.harness.app;

import com.jujin.harness.analysis.AnalysisModule;
import com.jujin.harness.data.DataModule;
import com.jujin.harness.scheduler.SchedulerModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;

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
        // HTTP 默认随机端口（port=0 由 OS 分配 ephemeral），仍可经 cascade 指定固定端口；
        // 实际端口落盘 runtime/http.port 供 CLI/前端/脚本发现。

        var app = FreewayApp.of(
            new AppModule(),
            new com.jujin.freeway.db.DbModule(),
            new DataModule(),
            new AnalysisModule(),
            new SchedulerModule(),
            new FlowModule(),
            new HttpModule()
        )
            .config(new AgentConfigLoader())
            .autoDiscovery(false)
            .start();

        // 实际端口（随机分配时由 OS 决定）落盘供 CLI/前端/脚本发现
        int port = app.get(com.jujin.freeway.http.WebServer.class).port();
        Files.writeString(agentDir.resolve("runtime/http.port"), String.valueOf(port));

        System.out.println("Freeway Harness started on http://localhost:" + port);
        // Full cascade snapshot (incl. CLI args) — the sole runtime-accurate source
        var llmKey = app.config().snapshot().get("LLM_API_KEY");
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
