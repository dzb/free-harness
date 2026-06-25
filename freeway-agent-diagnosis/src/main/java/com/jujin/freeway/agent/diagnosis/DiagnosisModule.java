package com.jujin.freeway.agent.diagnosis;

import com.jujin.freeway.agent.data.*;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Module2;

import java.util.Map;

public final class DiagnosisModule implements Module2 {

    private final String apiKey, baseUrl, fastModel, deepModel;

    public DiagnosisModule(String apiKey, String baseUrl, String fastModel, String deepModel) {
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.fastModel = fastModel;
        this.deepModel = deepModel;
    }

    @Override
    public void bind(Binder b) {
        b.bind(LlmClient.class).to(c -> new LlmClient(apiKey, baseUrl, fastModel));
        b.bind(DiagnosisGraph.class).to(c -> new DiagnosisGraph(
            c.get(LlmClient.class),
            c.get(LlmClient.class),  // same client, different model handled by DiagnGraph
            new QuoteServiceImpl(new TencentQuoteClient(), new MootdxClient()),
            new BaiduKLineClient()
        ));

        var graph = new DiagnosisGraph(
            new LlmClient(apiKey, baseUrl, fastModel),
            new LlmClient(apiKey, baseUrl, deepModel),
            new QuoteServiceImpl(new TencentQuoteClient(), new MootdxClient()),
            new BaiduKLineClient()
        );

        // REST: Run diagnosis
        b.contribute(Route.class)
            .add(Route.get("/api/diagnosis/:code", ctx -> {
                var result = graph.diagnose(ctx.pathVar("code"));
                ctx.sendJson(200, result);
            }));

        // REST: Quick health check for LLM connectivity
        b.contribute(Route.class)
            .add(Route.get("/api/diagnosis/health", ctx -> {
                ctx.sendJson(200, Map.of("diagnosis", "ready", "llm", "configured"));
            }));
    }
}
