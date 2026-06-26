package com.jujin.freeway.agent.diagnosis;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Module2;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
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
        b.contribute(Route.class)
            .add(Route.get("/api/diagnosis/health", ctx -> {
                ctx.sendJson(200, Map.of(
                    "diagnosis", ready ? "ready" : "disabled",
                    "llm", ready ? "configured" : "missing — set LLM_API_KEY, LLM_BASE_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL",
                    "markets", ready ? "CN,US,HK" : "none"
                ));
            }));

        if (!ready) {
            // Register routes with helpful error when LLM is not configured
            b.contribute(Route.class)
                .add(Route.get("/api/diagnosis/{code}", ctx ->
                    ctx.sendJson(503, Map.of("error", "LLM not configured",
                        "help", "Set env: LLM_API_KEY, LLM_BASE_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL"))));
            b.contribute(Route.class)
                .add(Route.get("/api/us/diagnosis/{ticker}", ctx ->
                    ctx.sendJson(503, Map.of("error", "LLM not configured",
                        "help", "Set env: LLM_API_KEY, LLM_BASE_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL"))));
            b.contribute(Route.class)
                .add(Route.get("/api/hk/diagnosis/{code}", ctx ->
                    ctx.sendJson(503, Map.of("error", "LLM not configured",
                        "help", "Set env: LLM_API_KEY, LLM_BASE_URL, LLM_FAST_MODEL, LLM_DEEP_MODEL"))));
            return;
        }

        var fastLlm = new LlmClient(apiKey, baseUrl, fastModel);
        var deepLlm = new LlmClient(apiKey, baseUrl, deepModel);
        var graph = new DiagnosisGraph(fastLlm, deepLlm,
            new QuoteServiceImpl(new TencentQuoteClient(), new MootdxClient()),
            new BaiduKLineClient());

        b.bind(LlmClient.class).to(c -> fastLlm);
        b.bind(DiagnosisGraph.class).to(c -> graph);

        // ── A-share diagnosis ─────────────────────────────────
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

    private static String decode(String s) {
        return URLDecoder.decode(s, StandardCharsets.UTF_8);
    }
}
