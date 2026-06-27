package com.jujin.agent.app;

import com.jujin.agent.analysis.AnalysisModule;
import com.jujin.agent.data.AgentConfig;
import com.jujin.agent.data.DataModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.ioc.Module2;

public class AgentApp {
    public static void main(String[] args) throws Exception {
        var config = new AgentConfig();
        System.setProperty("llm.apiKey", config.apiKey());

        var modules = new Module2[]{
                new HttpModule(),
                new AppModule(config),
                new DataModule(),
                new AnalysisModule(),
        };

        try (var runtime = FreewayApp.run(args, modules)) {
            System.out.println("Freeway Agent started on http://localhost:8080");
            System.out.println("  LLM: " + (!config.apiKey().isBlank() ? "enabled" : "disabled"));
            Thread.currentThread().join();
        }
    }

}
