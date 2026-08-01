package com.jujin.agent.app;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.data.DataModule;
import com.jujin.agent.scheduler.SchedulerModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;

import java.nio.file.Files;
import java.nio.file.Path;

public final class AgentApp {

    public static void main(String[] args) throws Exception {
        var agentDir = Path.of(System.getProperty("user.home"), ".freeway-agent");

        // Ensure runtime directories
        Files.createDirectories(agentDir.resolve("logs"));
        Files.createDirectories(agentDir.resolve("runtime"));

        // Write PID file
        Files.writeString(agentDir.resolve("runtime/agent.pid"),
            String.valueOf(ProcessHandle.current().pid()));

        // Register shutdown hook to delete PID file
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try { Files.deleteIfExists(agentDir.resolve("runtime/agent.pid")); }
            catch (Exception ignored) {}
        }));

        setDefault("freeway.db.url",
            "jdbc:h2:file:" + agentDir + "/store/h2/fundamentals;AUTO_SERVER=TRUE;MODE=MySQL");
        setDefault("freeway.db.username", "sa");
        setDefault("freeway.db.password", "");
        setDefault("INFOWAY_API_KEY", "8e5fd53c453a4038af815b5cadbc2cec-infoway");

        var app = FreewayApp.of(
            new AppModule(),
            new com.jujin.freeway.db.DbModule(),
            new DataModule(),
            new AnalysisModule(),
            new SchedulerModule(),
            new FlowModule(),
            new HttpModule()
        )
            .configLoader(new AgentConfigLoader())
            .start();

        System.out.println("Freeway Agent started on http://localhost:8080");
        System.out.println("  LLM: " +
            (ConfigBootstrap.resolveApiKey() != null ? "enabled" : "disabled"));
    }

    /** Set a system property only if no existing value in the config cascade. */
    private static void setDefault(String key, String value) {
        if (ConfigBootstrap.resolve(key) == null) {
            System.setProperty(key, value);
        }
    }
}
