package com.jujin.freeway.agent.app;

import com.jujin.freeway.agent.data.QuoteModule;
import com.jujin.freeway.boot.FreewayApp;
import com.jujin.freeway.http.HttpModule;

public class AgentApp {
    public static void main(String[] args) throws Exception {
        try (var runtime = FreewayApp.run(args, new HttpModule(), new QuoteModule())) {
            System.out.println("Freeway Agent started on http://localhost:8080");
            System.out.println("  GET /api/quote/{code}          — 实时行情");
            System.out.println("  GET /api/quote/{code}/kline   — K线");
            System.out.println("  GET /api/quotes/batch?codes=600519,000858 — 批量行情");
            System.out.println("  GET /healthz                    — 健康检查");
            Thread.currentThread().join();
        }
    }
}
