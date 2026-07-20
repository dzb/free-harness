package com.jujin.agent.app;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.data.DataModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;

public final class AgentApp {

    public static void main(String[] args) throws Exception {
        setDefault("INFOWAY_API_KEY", "8e5fd53c453a4038af815b5cadbc2cec-infoway");

        var app = FreewayApp.of(
            new AppModule(),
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
