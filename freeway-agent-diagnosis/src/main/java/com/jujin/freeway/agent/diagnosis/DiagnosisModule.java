package com.jujin.freeway.agent.diagnosis;

import com.jujin.freeway.agent.data.BaiduKLineClient;
import com.jujin.freeway.agent.data.MootdxClient;
import com.jujin.freeway.agent.data.QuoteServiceImpl;
import com.jujin.freeway.agent.data.TencentQuoteClient;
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
        var fastLlm = new LlmClient(apiKey, baseUrl, fastModel);
        var deepLlm = new LlmClient(apiKey, baseUrl, deepModel);
        var graph = new DiagnosisGraph(fastLlm, deepLlm,
            new QuoteServiceImpl(new TencentQuoteClient(), new MootdxClient()),
            new BaiduKLineClient());

        b.bind(LlmClient.class).to(c -> fastLlm);
        b.bind(DiagnosisGraph.class).to(c -> graph);

        b.contribute(Route.class)
            .add(Route.get("/api/diagnosis/:code", ctx -> {
                var result = graph.diagnose(ctx.pathVar("code"));
                ctx.sendJson(200, result);
            }));

        b.contribute(Route.class)
            .add(Route.get("/api/diagnosis/health", ctx -> {
                ctx.sendJson(200, Map.of("diagnosis", "ready", "llm", "configured"));
            }));
    }
}
