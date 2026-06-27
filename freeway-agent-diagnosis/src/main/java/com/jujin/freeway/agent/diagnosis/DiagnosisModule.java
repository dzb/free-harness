package com.jujin.freeway.agent.diagnosis;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.http.sse.SseEmitter;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Module2;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

public final class DiagnosisModule implements Module2 {

    private final String apiKey, baseUrl, fastModel, deepModel;
    private final boolean ready;

    public DiagnosisModule(String apiKey, String baseUrl, String fastModel, String deepModel) {
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.fastModel = fastModel;
        this.deepModel = deepModel;
        this.ready = apiKey != null && !apiKey.isBlank()
            && baseUrl != null && !baseUrl.isBlank()
            && fastModel != null && !fastModel.isBlank()
            && deepModel != null && !deepModel.isBlank();
    }

    @Override
    public void bind(Binder b) {
        // Always bind health endpoint
        // ── Multi-stock comparison ─────────────────────────
        b.contribute(Route.class)
            .add(Route.get("/api/compare", ctx -> {
                String raw = ctx.queryParam("codes");
                if (raw == null || raw.isBlank()) {
                    ctx.sendJson(400, Map.of("error", "codes required")); return;
                }
                Market market = Market.detect(raw.split(",")[0]);
                String[] codes = raw.split(",");
                var results = new ArrayList<Map<String, Object>>();
                for (String code : codes) {
                    try {
                        var r = graph.diagnose(code.trim(), market);
                        var m = new LinkedHashMap<String, Object>();
                        m.put("code", r.ticker()); m.put("name", r.tickerName());
                        m.put("decision", r.decision().name()); m.put("confidence", r.confidence());
                        m.put("position", r.position());
                        m.put("reasoning", r.reasoning() != null && r.reasoning().length() > 120
                            ? r.reasoning().substring(0, 120) + "..." : r.reasoning());
                        results.add(m);
                    } catch (Exception e) {
                        results.add(Map.of("code", code.trim(), "error", e.getMessage()));
                    }
                }
                // Run comparative synthesis
                if (results.size() >= 2 && ready) {
                    try {
                        StringBuilder ctx2 = new StringBuilder("对比以下股票的分析结果:\n");
                        for (var r : results) {
                            ctx2.append(r.get("code")).append(" ").append(r.get("name"))
                                .append(": ").append(r.get("decision"))
                                .append(" (").append(r.get("confidence")).append("%)\n");
                        }
                        var comparison = deepLlm.chatStructured(
                            "Compare these stocks and recommend the best. Output JSON: {\"recommendation\":\"<which stock and why in Chinese>\",\"ranking\":[\"code1\",\"code2\"],\"rationale\":\"<brief reasoning>\"}",
                            ctx2.toString());
                        String rec = comparison.getString("recommendation");
                        ctx.sendJson(200, Map.of("stocks", results,
                            "recommendation", rec != null ? rec : "",
                            "ranking", comparison.getArray("ranking") != null
                                ? comparison.getArray("ranking").toString() : "[]"));
                        return;
                    } catch (Exception ignored) {}
                }
                ctx.sendJson(200, Map.of("stocks", results));
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/diagnosis/health", ctx -> {
                ctx.sendJson(200, Map.of(
                    "diagnosis", ready ? "ready" : "disabled",
                    "llm", ready ? "configured" : "missing — set LLM_API_KEY, LLM_BASE_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL",
                    "markets", ready ? "CN,US,HK" : "none"
                ));
            }));

        if (!ready) {
            var help = Map.of("error", "LLM not configured",
                "help", "Set env: LLM_API_KEY, LLM_BASE_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL");
            b.contribute(Route.class)
                .add(Route.get("/api/diagnosis/{code}", ctx -> ctx.sendJson(503, help)));
            b.contribute(Route.class)
                .add(Route.get("/api/us/diagnosis/{ticker}", ctx -> ctx.sendJson(503, help)));
            b.contribute(Route.class)
                .add(Route.get("/api/hk/diagnosis/{code}", ctx -> ctx.sendJson(503, help)));
            b.contribute(Route.class)
                .add(Route.get("/api/diagnosis/{code}/stream", ctx -> ctx.sendJson(503, help)));
            b.contribute(Route.class)
                .add(Route.get("/api/us/diagnosis/{ticker}/stream", ctx -> ctx.sendJson(503, help)));
            b.contribute(Route.class)
                .add(Route.get("/api/hk/diagnosis/{code}/stream", ctx -> ctx.sendJson(503, help)));
            return;
        }

        var fastLlm = new LlmClient(apiKey, baseUrl, fastModel);
        var deepLlm = new LlmClient(apiKey, baseUrl, deepModel);
        var newsClient = new NewsClient();
        var fundFlowClient = new FundFlowClient();
        var memory = new DiagnosisMemory(
            java.nio.file.Path.of(System.getProperty("user.home"), ".freeway-agent"));
        var klineRepo = new com.jujin.freeway.agent.data.db.KLineRepository(
            QuoteModule.h2DataSource());
        var graph = new DiagnosisGraph(fastLlm, deepLlm,
            new QuoteServiceImpl(new TencentQuoteClient(), new MootdxClient()),
            new BaiduKLineClient(), newsClient, fundFlowClient, memory, klineRepo);
        // Wire EventBus after container is built
        b.contribute(com.jujin.freeway.ioc.RuntimeHook.class).add("diag.eventbus", new com.jujin.freeway.ioc.RuntimeHook() {
            @Override public void start(com.jujin.freeway.ioc.Container c) {
                graph.setEventBus(c.get(com.jujin.freeway.ioc.EventBus.class));
            }
        });

        b.bind(LlmClient.class).to(c -> fastLlm);
        b.bind(DiagnosisGraph.class).to(c -> graph);

        // ── Backtest endpoint ────────────────────────────────
        var dao = new com.jujin.freeway.agent.data.db.KLineRepository(
            QuoteModule.h2DataSource());
        var backtest = new BacktestService(graph, dao);
        b.contribute(Route.class)
            .add(Route.get("/api/backtest/{code}", ctx -> {
                String code = decode(ctx.pathVar("code"));
                String fromStr = ctx.queryParam("from");
                String toStr = ctx.queryParam("to");
                LocalDate from = fromStr != null ? LocalDate.parse(fromStr)
                    : LocalDate.now().minusMonths(1);
                LocalDate to = toStr != null ? LocalDate.parse(toStr)
                    : LocalDate.now();
                Market market = Market.detect(code);
                if (market != Market.CN) {
                    ctx.sendJson(400, Map.of("error", "Backtest only supports A-shares currently"));
                    return;
                }
                var stats = backtest.run(code, Market.CN, from, to);
                var resp = new LinkedHashMap<String, Object>();
                resp.put("code", code); resp.put("from", from.toString());
                resp.put("to", to.toString());
                resp.put("totalRuns", stats.totalRuns());
                resp.put("wins", stats.wins()); resp.put("losses", stats.losses());
                resp.put("winRate", String.format("%.1f%%", stats.winRate() * 100));
                resp.put("avgReturn", String.format("%+.2f%%", stats.avgReturn() * 100));
                resp.put("decisionWinRates", stats.decisionWinRates());
                resp.put("decisionCounts", stats.decisionCounts());
                ctx.sendJson(200, resp);
            }));

        // ── SSE streaming diagnosis (must register before non-stream) ──
        var sseRoutes = b.contribute(Route.class);
        sseRoutes.add(Route.get("/api/diagnosis/{code}/stream", ctx -> {
            try (var emitter = ctx.sse()) {
                graph.diagnose(decode(ctx.pathVar("code")), Market.CN, event -> {
                    synchronized (emitter) {
                        try { emitter.send(JsonUtils.stringify(toMap(event))); } catch (Exception ignored) {}
                    }
                });
            }
        }));
        sseRoutes.add(Route.get("/api/us/diagnosis/{ticker}/stream", ctx -> {
            try (var emitter = ctx.sse()) {
                graph.diagnose(decode(ctx.pathVar("ticker")), Market.US, event -> {
                    synchronized (emitter) {
                        try { emitter.send(JsonUtils.stringify(toMap(event))); } catch (Exception ignored) {}
                    }
                });
            }
        }));
        sseRoutes.add(Route.get("/api/hk/diagnosis/{code}/stream", ctx -> {
            try (var emitter = ctx.sse()) {
                graph.diagnose(decode(ctx.pathVar("code")), Market.HK, event -> {
                    synchronized (emitter) {
                        try { emitter.send(JsonUtils.stringify(toMap(event))); } catch (Exception ignored) {}
                    }
                });
            }
        }));

        // ── A-share diagnosis (non-stream, registered after stream) ──
        b.contribute(Route.class)
            .add(Route.get("/api/diagnosis/{code}", ctx -> {
                var result = graph.diagnose(decode(ctx.pathVar("code")), Market.CN);
                ctx.sendJson(200, result);
            }));

        // ── US stock diagnosis ────────────────────────────────
        b.contribute(Route.class)
            .add(Route.get("/api/us/diagnosis/{ticker}", ctx -> {
                var result = graph.diagnose(decode(ctx.pathVar("ticker")), Market.US);
                ctx.sendJson(200, result);
            }));

        // ── HK stock diagnosis ────────────────────────────────
        b.contribute(Route.class)
            .add(Route.get("/api/hk/diagnosis/{code}", ctx -> {
                var result = graph.diagnose(decode(ctx.pathVar("code")), Market.HK);
                ctx.sendJson(200, result);
            }));
    }

    private static Map<String, Object> toMap(DiagnosisEvent e) {
        var m = new LinkedHashMap<String, Object>();
        m.put("node", e.node());
        m.put("status", e.status());
        m.put("label", e.label());
        m.put("message", e.message());
        m.put("progress", e.progress());
        if (e.extra() != null && !e.extra().isEmpty()) m.put("extra", e.extra());
        return m;
    }

    private static String decode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }
}
