package com.jujin.freeway.agent.app;

import com.jujin.freeway.agent.data.QuoteModule;
import com.jujin.freeway.agent.diagnosis.DiagnosisModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.http.HttpModule;

public class AgentApp {
    public static void main(String[] args) throws Exception {
        // LLM config — all via env / -D flags, no vendor defaults
        //   LLM_API_KEY         = required
        //   LLM_BASE_URL        = https://api.deepseek.com/v1 / https://api.openai.com/v1 / ...
        //   LLM_FAST_MODEL      = deepseek-v4-flash / gpt-4o-mini / claude-haiku-4-5 / ...
        //   LLM_DEEP_MODEL      = deepseek-v4-pro   / gpt-4o     / claude-sonnet-4-6 / ...
        String apiKey = System.getProperty("LLM_API_KEY", System.getenv("LLM_API_KEY"));
        String baseUrl = System.getProperty("LLM_BASE_URL",
            System.getenv().getOrDefault("LLM_BASE_URL", "https://api.deepseek.com/v1"));
        String fastModel = System.getProperty("LLM_FAST_MODEL",
            System.getenv().getOrDefault("LLM_FAST_MODEL", "deepseek-v4-flash"));
        String deepModel = System.getProperty("LLM_DEEP_MODEL",
            System.getenv().getOrDefault("LLM_DEEP_MODEL", "deepseek-v4-pro"));

        boolean llmReady = apiKey != null && !apiKey.isBlank()
            && baseUrl != null && !baseUrl.isBlank()
            && fastModel != null && !fastModel.isBlank()
            && deepModel != null && !deepModel.isBlank();

        var modules = llmReady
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
            System.out.println("  GET /api/diagnosis/:code      — AI诊股");
            System.out.println("  GET /healthz                   — 健康检查");
            if (!llmReady) {
                System.out.println("  ⚠ LLM not configured — set LLM_API_KEY, LLM_BASE_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL");
            }
            Thread.currentThread().join();
        }
    }
}
