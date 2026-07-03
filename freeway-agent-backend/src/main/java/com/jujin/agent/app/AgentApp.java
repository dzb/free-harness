package com.jujin.agent.app;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.data.ConfigStore;
import com.jujin.agent.data.DataModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.flow.FlowModule;
import com.jujin.freeway.http.HttpModule;

public class AgentApp {

    public static void main(String[] args) throws Exception {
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
                (ConfigStore.resolveApiKey() != null ? "enabled" : "disabled")
        );
    }
}
