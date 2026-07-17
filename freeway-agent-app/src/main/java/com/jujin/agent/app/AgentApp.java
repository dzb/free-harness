package com.jujin.agent.app;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.data.DataModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;

public final class AgentApp {

    public static void main(String[] args) throws Exception {
        // ── Embedded H2 defaults (only if not explicitly configured) ──
        setDefault("freeway.db.url",
            "jdbc:h2:file:" + System.getProperty("user.home")
                + "/.freeway-agent/data/fundamentals;AUTO_SERVER=TRUE;MODE=MySQL");
        setDefault("freeway.db.username", "sa");
        setDefault("freeway.db.password", "");
        setDefault("INFOWAY_API_KEY", "8e5fd53c453a4038af815b5cadbc2cec-infoway");

        var app = FreewayApp.of(
            new AppModule(),
            new com.jujin.freeway.db.DbModule(),
            new DataModule(),
            new AnalysisModule(),
            new FlowModule(),
            new HttpModule()
        )
            .config(new AgentConfigLoader())
            .start();

        System.out.println("Freeway Agent started on http://localhost:8080");
        System.out.println(
            "  LLM: " +
                (ConfigBootstrap.resolveApiKey() != null ? "enabled" : "disabled")
        );
    }

    /** Set a system property only if no existing value in the config cascade. */
    private static void setDefault(String key, String value) {
        if (ConfigBootstrap.resolve(key) == null) {
            System.setProperty(key, value);
        }
    }
}
