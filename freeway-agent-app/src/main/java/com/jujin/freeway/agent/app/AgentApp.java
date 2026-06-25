package com.jujin.freeway.agent.app;

import com.jujin.freeway.agent.data.QuoteModule;
import com.jujin.freeway.agent.diagnosis.DiagnosisModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.http.HttpModule;

public class AgentApp {
    public static void main(String[] args) throws Exception {
        String apiKey = System.getProperty("LLM_API_KEY", System.getenv("LLM_API_KEY"));
        String baseUrl = System.getProperty("LLM_BASE_URL",
            System.getenv().getOrDefault("LLM_BASE_URL", "https://api.deepseek.com/v1"));
        String fastModel = System.getProperty("LLM_FAST_MODEL", "deepseek-v4-flash");
        String deepModel = System.getProperty("LLM_DEEP_MODEL", "deepseek-v4-pro");

        var modules = apiKey != null && !apiKey.isBlank()
            ? new com.jujin.freeway.ioc.Module2[]{
                new HttpModule(), new QuoteModule(),
                new DiagnosisModule(apiKey, baseUrl, fastModel, deepModel)
              }
            : new com.jujin.freeway.ioc.Module2[]{
                new HttpModule(), new QuoteModule()
              };

        try (var runtime = FreewayApp.run(args, modules)) {
            System.out.println("Freeway Agent started on http://localhost:8080");
            System.out.println("  GET /api/quote/:code           — 实时行情");
            System.out.println("  GET /api/quote/:code/kline    — K线");
            System.out.println("  GET /api/screen                — 选股信号");
            System.out.println("  GET /api/diagnosis/:code      — AI诊股（需 LLM_API_KEY）");
            System.out.println("  GET /healthz                   — 健康检查");
            if (apiKey == null || apiKey.isBlank()) {
                System.out.println("  ⚠ LLM_API_KEY not set — diagnosis endpoints disabled");
            }
            Thread.currentThread().join();
        }
    }
}
