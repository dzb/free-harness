package com.jujin.freeway.agent.app;

import com.jujin.freeway.agent.data.EventsModule;
import com.jujin.freeway.agent.data.GlobalQuoteModule;
import com.jujin.freeway.agent.data.QuoteModule;
import com.jujin.freeway.agent.data.SchedulerModule;
import com.jujin.freeway.agent.diagnosis.DiagnosisModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.http.HttpModule;
import com.jujin.freeway.http.staticfile.StaticResourceMount;

public class AgentApp {
    public static void main(String[] args) throws Exception {
        // LLM config — all via env / -D flags, no vendor defaults
        //   LLM_API_KEY         = required
        //   LLM_BASE_URL        = https://api.deepseek.com/v1 / https://api.openai.com/v1 / ...
        //   LLM_FAST_MODEL      = deepseek-v4-flash / gpt-4o-mini / claude-haiku-4-5 / ...
        //   LLM_DEEP_MODEL      = deepseek-v4-pro   / gpt-4o     / claude-sonnet-4-6 / ...
        String apiKey = pickFirst(
            System.getProperty("LLM_API_KEY"),
            System.getenv("LLM_API_KEY"),
            System.getProperty("DEEPSEEK_API_KEY"),
            System.getenv("DEEPSEEK_API_KEY"));
        String baseUrl = System.getProperty("LLM_BASE_URL",
            System.getenv().getOrDefault("LLM_BASE_URL", "https://api.deepseek.com/v1"));
        String fastModel = System.getProperty("LLM_FAST_MODEL",
            System.getenv().getOrDefault("LLM_FAST_MODEL", "deepseek-v4-flash"));
        String deepModel = System.getProperty("LLM_DEEP_MODEL",
            System.getenv().getOrDefault("LLM_DEEP_MODEL", "deepseek-v4-pro"));
        String backupUrl = System.getProperty("LLM_BACKUP_URL",
            System.getenv("LLM_BACKUP_URL"));

        var modules = new com.jujin.freeway.ioc.Module2[]{
            new HttpModule(), new QuoteModule(), new GlobalQuoteModule(),
            new EventsModule(), new SchedulerModule(),
            new DiagnosisModule(apiKey, baseUrl, backupUrl, fastModel, deepModel),
            // Serve frontend SPA from classpath (fallthrough for SPA routing)
            b -> b.contribute(StaticResourceMount.class)
                .add(StaticResourceMount.classpath("/", "/frontend").fallthrough(true))
        };

        try (var runtime = FreewayApp.run(args, modules)) {
            System.out.println("Freeway Agent started on http://localhost:8080");
            System.out.println("  A-share:");
            System.out.println("    GET /api/quote/{code}             — 实时行情");
            System.out.println("    GET /api/quote/{code}/kline       — K线");
            System.out.println("    GET /api/screen                  — 选股信号");
            System.out.println("    GET /api/diagnosis/{code}         — AI诊股 (技术/基本面/舆情)");
            System.out.println("  US:");
            System.out.println("    GET /api/us/quote/{ticker}        — 美股行情");
            System.out.println("    GET /api/us/watchlist            — 美股自选");
            System.out.println("    GET /api/us/kline/{ticker}        — 美股K线");
            System.out.println("    GET /api/us/diagnosis/{ticker}    — AI诊股 (技术/基本面/舆情)");
            System.out.println("    GET /api/us/indicator/{ticker}/{name} — 技术指标");
            System.out.println("  HK:");
            System.out.println("    GET /api/hk/quote/{code}          — 港股行情");
            System.out.println("    GET /api/hk/watchlist            — 港股自选");
            System.out.println("    GET /api/hk/kline/{code}          — 港股K线");
            System.out.println("    GET /api/hk/diagnosis/{code}     — AI诊股 (技术/基本面/舆情)");
            System.out.println("    GET /api/hk/indicator/{code}/{name}  — 技术指标");
            System.out.println("  GET /api/events/stream            — 事件推送 (SSE)");
            System.out.println("  GET /healthz                       — 健康检查");
            System.out.println("  LLM diagnosis: " + (apiKey != null && !apiKey.isBlank()
                ? "enabled (CN/US/HK)" : "disabled — set LLM_API_KEY to enable"));
            Thread.currentThread().join();
        }
    }

    @SuppressWarnings("SameParameterValue")
    private static String pickFirst(String... values) {
        for (var v : values) {
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }
}
