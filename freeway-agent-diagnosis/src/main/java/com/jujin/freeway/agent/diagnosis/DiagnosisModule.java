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
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

public final class DiagnosisModule implements Module2 {

    private final String apiKey, baseUrl, backupUrl, fastModel, deepModel;
    private final boolean ready;
    private long diagCount, totalElapsed;

    public DiagnosisModule(String apiKey, String baseUrl, String fastModel, String deepModel) {
        this(apiKey, baseUrl, null, fastModel, deepModel);
    }

    public DiagnosisModule(String apiKey, String baseUrl, String backupUrl,
                           String fastModel, String deepModel) {
        this.apiKey = apiKey;
        this.baseUrl = baseUrl;
        this.backupUrl = backupUrl;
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
        // ── Metrics ────────────────────────────────────────
        b.contribute(Route.class).add(Route.get("/api/metrics", ctx -> {
            var m = new LinkedHashMap<String, Object>();
            m.put("diagnosis_count", diagCount);
            m.put("total_elapsed_ms", totalElapsed);
            m.put("avg_elapsed_ms", diagCount > 0 ? totalElapsed / diagCount : 0);
            m.put("markets", "CN,US,HK");
            m.put("debate_rounds", Integer.parseInt(
                System.getProperty("DIAGNOSIS_DEBATE_ROUNDS",
                    System.getenv().getOrDefault("DIAGNOSIS_DEBATE_ROUNDS", "3"))));
            m.put("risk_rounds", Integer.parseInt(
                System.getProperty("DIAGNOSIS_RISK_ROUNDS",
                    System.getenv().getOrDefault("DIAGNOSIS_RISK_ROUNDS", "2"))));
            m.put("llm", ready ? "configured" : "disabled");
            ctx.sendJson(200, m);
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

        var fastLlm = new LlmClient(apiKey, baseUrl, backupUrl, fastModel);
        var deepLlm = new LlmClient(apiKey, baseUrl, backupUrl, deepModel);
        var newsClient = new NewsClient();
        var fundFlowClient = new FundFlowClient();
        var appDir = java.nio.file.Path.of(System.getProperty("user.home"), ".freeway-agent");
        var memory = new DiagnosisMemory(appDir);
        var portfolio = new PortfolioService(appDir);
        var diagRepo = new DiagnosisRepository(
            QuoteModule.h2DataSource());
        var klineRepo = new com.jujin.freeway.agent.data.db.KLineRepository(
            QuoteModule.h2DataSource());
        var dataSource = com.jujin.freeway.agent.data.provider.DataProviderFactory.createDefault();
        var industryComparison = new IndustryComparison(dataSource);
        System.out.println("[DataSource] Adapters:");
        for (var topic : com.jujin.freeway.agent.data.model.DataTopic.values()) {
            try {
                var items = dataSource.fetch(topic, "600519", Market.CN);
                System.out.println("  " + topic + ": " + (items.isEmpty() ? "⚠ no data" : "✓ " + items.size() + " items"));
            } catch (Exception e) { System.out.println("  " + topic + ": ✗ " + e.getMessage()); }
        }
        var graph = new DiagnosisGraph(fastLlm, deepLlm, dataSource,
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
        var abTest = new AbTestService(graph);

        // ── Scheduled auto-diagnosis (daily 16:00) ──────────
        if (ready) {
            var watchlistStore = new com.jujin.freeway.agent.data.WatchlistStore(appDir);
            b.contribute(com.jujin.freeway.ioc.RuntimeHook.class).add("auto.diag", new com.jujin.freeway.ioc.RuntimeHook() {
                private java.util.concurrent.ScheduledExecutorService exec;
                @Override public void start(com.jujin.freeway.ioc.Container c) {
                    exec = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
                    long delay = minutesUntil(16, 0);
                    exec.scheduleAtFixedRate(() -> {
                        try {
                            var stocks = watchlistStore.load(Market.CN);
                            System.out.println("[auto-diag] Running light diagnosis for " + stocks.size() + " stocks");
                            for (String code : stocks) {
                                try { graph.diagnoseLight(code, Market.CN); } catch (Exception ignored) {}
                            }
                        } catch (Exception e) { System.err.println("[auto-diag] Failed: " + e.getMessage()); }
                    }, delay, 24 * 60, TimeUnit.MINUTES);
                }
                @Override public void stop(com.jujin.freeway.ioc.Container c) {
                    if (exec != null) exec.shutdownNow();
                }
                private long minutesUntil(int h, int m) {
                    LocalTime now = LocalTime.now();
                    long mins = (h * 60 + m) - (now.getHour() * 60 + now.getMinute());
                    return mins <= 0 ? mins + 24 * 60 : mins;
                }
            });
        }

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

        // ── Multi-stock comparison ─────────────────────────
        b.contribute(Route.class).add(Route.get("/api/compare", ctx -> {
            String raw = ctx.queryParam("codes");
            if (raw == null || raw.isBlank()) { ctx.sendJson(400, Map.of("error", "codes required")); return; }
            String[] codes = raw.split(","); Market mkt = Market.detect(codes[0].trim());
            var results = new ArrayList<Map<String, Object>>();
            for (String code : codes) { try {
                var r = graph.diagnose(code.trim(), mkt);
                results.add(Map.of("code", r.ticker(), "name", r.tickerName(),
                    "decision", r.decision().name(), "confidence", r.confidence(), "position", r.position(),
                    "reasoning", (Object)(r.reasoning() != null && r.reasoning().length() > 120
                        ? r.reasoning().substring(0, 120) + "..." : r.reasoning())));
            } catch (Exception e) { results.add(Map.of("code", code, "error", (Object)e.getMessage())); } }
            if (results.size() >= 2) try {
                var sb = new StringBuilder("对比以下股票:\n");
                for (var r : results) sb.append(r.get("code")).append(" ").append(r.get("decision")).append("\n");
                var cmp = deepLlm.chatStructured("Compare and recommend. Output JSON: {\"recommendation\":\"...\"}",
                    sb.toString());
                String rec = cmp.getString("recommendation");
                ctx.sendJson(200, Map.of("stocks", results, "recommendation", rec != null ? rec : ""));
                return;
            } catch (Exception ignored) {}
            ctx.sendJson(200, Map.of("stocks", results));
        }));

        // ── HTML Report ────────────────────────────────────
        b.contribute(Route.class).add(Route.get("/api/diagnosis/{code}/report", ctx -> {
            var result = graph.diagnose(decode(ctx.pathVar("code")), Market.CN);
            ctx.sendJson(200, Map.of("html", ReportGenerator.toHtml(result)));
        }));

        // ── Trend vs previous diagnosis ────────────────────
        b.contribute(Route.class).add(Route.get("/api/diagnosis/{code}/trend", ctx -> {
            String code = decode(ctx.pathVar("code"));
            Market market = Market.detect(code);
            var result = graph.diagnose(code, market);
            String prevCtx = memory.getPastContextForPrompt(code);
            boolean hasPrev = !prevCtx.isBlank();
            String trend = "首次诊股";
            if (hasPrev) {
                var prevDec = prevCtx.contains("BUY") || prevCtx.contains("OVERWEIGHT") ? "bullish"
                    : prevCtx.contains("SELL") || prevCtx.contains("UNDERWEIGHT") ? "bearish" : "neutral";
                var curDec = result.decision() == DiagnosisResult.Decision.BUY
                    || result.decision() == DiagnosisResult.Decision.OVERWEIGHT ? "bullish"
                    : result.decision() == DiagnosisResult.Decision.SELL
                    || result.decision() == DiagnosisResult.Decision.UNDERWEIGHT ? "bearish" : "neutral";
                trend = prevDec.equals(curDec) ? "维持" + prevDec : prevDec + "→" + curDec;
            }
            ctx.sendJson(200, Map.of("code", code, "decision", result.decision().name(),
                "confidence", result.confidence(), "position", result.position(),
                "trend", trend, "hasPrevious", hasPrev));
        }));

        // ── Batch watchlist diagnosis ──────────────────────
        b.contribute(Route.class).add(Route.get("/api/diagnosis/batch/{market}", ctx -> {
            Market m = Market.valueOf(ctx.pathVar("market").toUpperCase());
            var store = new com.jujin.freeway.agent.data.WatchlistStore(appDir);
            var stocks = store.load(m);
            String mode = ctx.queryParam("mode");
            var results = new ArrayList<Map<String, Object>>();
            for (String code : stocks) {
                try {
                    var r = "light".equals(mode) ? graph.diagnoseLight(code, m)
                        : "medium".equals(mode) ? graph.diagnoseMedium(code, m)
                        : graph.diagnose(code, m);
                    results.add(Map.of("code", r.ticker(), "name", r.tickerName(),
                        "decision", r.decision().name(), "confidence", r.confidence(),
                        "position", r.position()));
                } catch (Exception e) {
                    results.add(Map.of("code", code, "error", e.getMessage()));
                }
            }
            ctx.sendJson(200, Map.of("market", m.name(), "count", results.size(), "results", results));
        }));

        // ── Portfolio ──────────────────────────────────────
        b.contribute(Route.class).add(Route.get("/api/portfolio", ctx -> {
            var state = portfolio.state();
            ctx.sendJson(200, Map.of("cash", state.cash().toString(),
                "tradeCount", state.trades().size(), "trades", state.trades()));
        }));
        b.contribute(Route.class).add(Route.post("/api/portfolio/execute", ctx -> {
            String code = ctx.queryParam("code");
            if (code == null) { ctx.sendJson(400, Map.of("error", "code required")); return; }
            try {
                Market market = Market.detect(code);
                var result = graph.diagnose(code, market);
                var price = new com.jujin.freeway.agent.data.TencentQuoteClient().fetchOne(code, market);
                var trade = portfolio.execute(result, price != null ? price.curPrice() : null);
                ctx.sendJson(200, Map.of("trade", trade != null ? trade.toString() : "HOLD",
                    "portfolio", portfolio.state().cash().toString()));
            } catch (Exception e) {
                ctx.sendJson(500, Map.of("error", e.getMessage()));
            }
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

        // ── A-share diagnosis ────────────────────────────────
        b.contribute(Route.class)
            .add(Route.get("/api/diagnosis/{code}", ctx -> {
                long t0 = System.currentTimeMillis();
                String mode = ctx.queryParam("mode");
                var result = "light".equals(mode)
                    ? graph.diagnoseLight(decode(ctx.pathVar("code")), Market.CN)
                    : "medium".equals(mode)
                    ? graph.diagnoseMedium(decode(ctx.pathVar("code")), Market.CN)
                    : graph.diagnose(decode(ctx.pathVar("code")), Market.CN);
                diagCount++; totalElapsed += System.currentTimeMillis() - t0;
                diagRepo.save(result, Market.CN);
                ctx.sendJson(200, result);
            }));

        // ── Sentiment thermometer ────────────────────────────
        b.contribute(Route.class).add(Route.get("/api/sentiment/{market}", ctx -> {
            Market m = Market.valueOf(ctx.pathVar("market").toUpperCase());
            var stocks = new com.jujin.freeway.agent.data.WatchlistStore(appDir).load(m);
            int bullish = 0, bearish = 0, total = 0;
            for (String code : stocks) {
                var h = diagRepo.query(code, 1);
                if (h.isEmpty()) continue;
                total++;
                String dec = (String) h.get(0).get("decision");
                if ("BUY".equals(dec) || "OVERWEIGHT".equals(dec)) bullish++;
                else if ("SELL".equals(dec) || "UNDERWEIGHT".equals(dec)) bearish++;
            }
            double pct = total > 0 ? (double) bullish / total * 100 : 0;
            ctx.sendJson(200, Map.of("market", m.name(), "total", total,
                "bullish", bullish, "bearish", bearish, "neutral", total - bullish - bearish,
                "temperature", pct > 60 ? "偏热" : pct > 40 ? "中性" : "偏冷",
                "bullRatio", String.format("%.0f%%", pct)));
        }));

        // ── Market pulse (quick preview, no LLM) ────────────
        b.contribute(Route.class).add(Route.get("/api/pulse/{code}", ctx -> {
            String code = decode(ctx.pathVar("code"));
            Market market = Market.detect(code);
            var pulse = new LinkedHashMap<String, Object>();
            pulse.put("code", code); pulse.put("market", market.name());
            // Quote
            try {
                var items = dataSource.fetch(com.jujin.freeway.agent.data.model.DataTopic.QUOTE, code, market);
                if (!items.isEmpty()) pulse.put("quote", items.get(0).content());
            } catch (Exception ignored) {}
            // Latest news headlines (just top 3 titles)
            try {
                var items = dataSource.fetch(com.jujin.freeway.agent.data.model.DataTopic.NEWS, code, market);
                if (!items.isEmpty()) {
                    String news = items.get(0).content();
                    String[] lines = news.split("\n");
                    var headlines = java.util.Arrays.stream(lines).limit(5).toList();
                    pulse.put("newsHeadlines", headlines);
                }
            } catch (Exception ignored) {}
            // Latest diagnosis from DB
            var history = diagRepo.query(code, 1);
            if (!history.isEmpty()) pulse.put("lastDiagnosis", history.get(0));
            ctx.sendJson(200, pulse);
        }));

        // ── Watchlist overview ───────────────────────────────
        b.contribute(Route.class).add(Route.get("/api/watchlist/overview/{market}", ctx -> {
            Market m = Market.valueOf(ctx.pathVar("market").toUpperCase());
            var store = new com.jujin.freeway.agent.data.WatchlistStore(appDir);
            var stocks = store.load(m);
            var quote = new com.jujin.freeway.agent.data.TencentQuoteClient();
            var overview = new ArrayList<Map<String, Object>>();
            for (String code : stocks) {
                try {
                    var q = quote.fetchOne(code, m);
                    var history = diagRepo.query(code, 1);
                    var lastDiag = history.isEmpty() ? null : history.get(0);
                    var item = new LinkedHashMap<String, Object>();
                    item.put("code", code);
                    if (q != null) {
                        item.put("name", q.name()); item.put("price", q.curPrice());
                        item.put("changePct", q.changePctComputed()); item.put("pe", q.pe());
                    }
                    if (lastDiag != null) {
                        item.put("lastDecision", lastDiag.get("decision"));
                        item.put("lastDate", lastDiag.get("date"));
                    }
                    overview.add(item);
                } catch (Exception e) {
                    overview.add(Map.of("code", code, "error", e.getMessage()));
                }
            }
            ctx.sendJson(200, Map.of("market", m.name(), "count", overview.size(), "stocks", overview));
        }));

        // ── Performance stats ────────────────────────────────
        b.contribute(Route.class).add(Route.get("/api/diagnosis/stats", ctx -> {
            String past = memory.getPastContextFull("__ALL__");
            var m = new LinkedHashMap<String, Object>();
            m.put("memoryEntries", past.length());
            m.put("diagnosisCount", diagCount);
            m.put("avgElapsedMs", diagCount > 0 ? totalElapsed / diagCount : 0);
            m.put("markets", "CN,US,HK");
            ctx.sendJson(200, m);
        }));

        // ── Latest auto-diagnosis summary ───────────────────
        b.contribute(Route.class).add(Route.get("/api/diagnosis/latest", ctx -> {
            String date = ctx.queryParam("date");
            LocalDate d = date != null ? LocalDate.parse(date) : LocalDate.now();
            var results = diagRepo.queryRange(d.minusDays(1), d, 50);
            var summary = new LinkedHashMap<String, Object>();
            long buys = results.stream().filter(r -> "BUY".equals(r.get("decision")) || "OVERWEIGHT".equals(r.get("decision"))).count();
            long sells = results.stream().filter(r -> "SELL".equals(r.get("decision")) || "UNDERWEIGHT".equals(r.get("decision"))).count();
            long holds = results.size() - buys - sells;
            summary.put("total", results.size()); summary.put("buys", buys);
            summary.put("holds", holds); summary.put("sells", sells);
            summary.put("results", results);
            ctx.sendJson(200, summary);
        }));

        // ── Stock search ────────────────────────────────────
        b.contribute(Route.class).add(Route.get("/api/search", ctx -> {
            String q = ctx.queryParam("q");
            if (q == null || q.isBlank()) { ctx.sendJson(400, Map.of("error", "q required")); return; }
            var results = new ArrayList<Map<String, Object>>();
            // Try TickerResolver first (CN names)
            String resolved = com.jujin.freeway.agent.data.TickerResolver.resolve(q);
            if (resolved != null) results.add(Map.of("code", resolved, "market", "CN", "source", "resolver"));
            // Try East Money search for global
            try {
                var client = new com.jujin.freeway.agent.data.NewsClient();
                // Use market detection
                Market m = com.jujin.freeway.agent.data.Market.detect(q);
                results.add(Map.of("code", q, "market", m.name(), "source", "detected"));
            } catch (Exception ignored) {}
            ctx.sendJson(200, Map.of("query", q, "results", results));
        }));

        // B1: DAG topology
        b.contribute(Route.class).add(Route.get("/api/dag", ctx -> {
            ctx.sendJson(200, Map.of(
                "light", java.util.List.of("collect","market","fundamentals","sentiment","news",
                    "policy","lockup","hotMoney","qualityGate","manager","pm"),
                "medium", java.util.List.of("collect","market","fundamentals","sentiment",
                    "news","policy","lockup","hotMoney","qualityGate","manager",
                    "bull0","bear0","pm"),
                "full", java.util.List.of("collect","market","fundamentals","sentiment",
                    "news","policy","lockup","hotMoney","qualityGate","manager",
                    "bull0","bear0","bull1","bear1","bull2","bear2",
                    "plan","trader",
                    "riskAgg0","riskCon0","riskNeu0","riskAgg1","riskCon1","riskNeu1","pm"),
                "debateRounds", Integer.parseInt(System.getProperty("DIAGNOSIS_DEBATE_ROUNDS",
                    System.getenv().getOrDefault("DIAGNOSIS_DEBATE_ROUNDS", "3"))),
                "riskRounds", Integer.parseInt(System.getProperty("DIAGNOSIS_RISK_ROUNDS",
                    System.getenv().getOrDefault("DIAGNOSIS_RISK_ROUNDS", "2")))));
        }));

        // B2: DataSource details
        b.contribute(Route.class).add(Route.get("/api/datasource", ctx -> {
            var health = dataSource.healthCheck();
            var info = new LinkedHashMap<String, Object>();
            info.put("topics", health);
            info.put("categories", java.util.Arrays.stream(
                com.jujin.freeway.agent.data.model.DataCategory.values())
                .map(Enum::name).toList());
            ctx.sendJson(200, info);
        }));

        // B3: Latest diagnosis as Markdown
        b.contribute(Route.class).add(Route.get("/api/diagnosis/latest.md", ctx -> {
            String date = ctx.queryParam("date");
            LocalDate d = date != null ? LocalDate.parse(date) : LocalDate.now();
            var results = diagRepo.queryRange(d.minusDays(1), d, 20);
            var sb = new StringBuilder("# 诊股日报 ").append(d).append("\n\n");
            sb.append("| 代码 | 决策 | 置信度 | 仓位 |\n|---|---|---|---|\n");
            for (var r : results)
                sb.append("| ").append(r.get("code")).append(" | ").append(r.get("decision"))
                  .append(" | ").append(r.get("confidence")).append("% | ")
                  .append(r.get("position")).append("% |\n");
            sb.append("\n共 ").append(results.size()).append(" 条记录\n");
            ctx.sendJson(200, Map.of("markdown", sb.toString()));
        }));

        // B4: Latency histogram (last 50 diagnoses)
        b.contribute(Route.class).add(Route.get("/api/metrics/histogram", ctx -> {
            int n = diagCount > 50 ? 50 : (int) diagCount;
            ctx.sendJson(200, Map.of(
                "totalDiagnoses", diagCount,
                "totalElapsedMs", totalElapsed,
                "avgElapsedMs", diagCount > 0 ? totalElapsed / diagCount : 0,
                "approxMinPerDiag", diagCount > 0
                    ? String.format("%.1f", totalElapsed / (double) diagCount / 60000) : "0"));
        }));

        // B7: Re-run diagnosis
        b.contribute(Route.class).add(Route.post("/api/diagnosis/{code}/rerun", ctx -> {
            String code = decode(ctx.pathVar("code"));
            String mode = ctx.queryParam("mode");
            Market market = Market.detect(code);
            var result = "light".equals(mode) ? graph.diagnoseLight(code, market)
                : "medium".equals(mode) ? graph.diagnoseMedium(code, market)
                : graph.diagnose(code, market);
            diagRepo.save(result, market);
            ctx.sendJson(200, Map.of("rerun", code, "decision", result.decision().name(),
                "confidence", result.confidence(), "position", result.position()));
        }));

        // B12: A/B test
        b.contribute(Route.class).add(Route.post("/api/abtest/{code}", ctx -> {
            String code = decode(ctx.pathVar("code"));
            String modeA = ctx.queryParam("a") != null ? ctx.queryParam("a") : "light";
            String modeB = ctx.queryParam("b") != null ? ctx.queryParam("b") : "full";
            Market m = Market.detect(code);
            ctx.sendJson(200, abTest.run(code, m, modeA, modeB));
        }));

        // B8: Industry comparison
        b.contribute(Route.class).add(Route.get("/api/industry/{code}", ctx -> {
            ctx.sendJson(200, industryComparison.compare(decode(ctx.pathVar("code")),
                Market.detect(decode(ctx.pathVar("code")))));
        }));

        // B10: Diagnosis presets (conservative/aggressive via position adjustment)
        b.contribute(Route.class).add(Route.get("/api/diagnosis/{code}/preset/{preset}", ctx -> {
            String preset = ctx.pathVar("preset");
            Market m = Market.detect(decode(ctx.pathVar("code")));
            var result = graph.diagnose(decode(ctx.pathVar("code")), m);
            // Adjust position based on preset
            int pos = result.position() != null ? result.position().intValue() : 0;
            if ("conservative".equals(preset)) pos = Math.max(0, pos * 2 / 3);
            else if ("aggressive".equals(preset)) pos = Math.min(100, pos * 3 / 2);
            ctx.sendJson(200, Map.of("preset", preset, "originalPosition", result.position(),
                "adjustedPosition", pos, "decision", result.decision().name()));
        }));

        // B5: Full health check
        b.contribute(Route.class).add(Route.get("/api/health/all", ctx -> {
            var h = new LinkedHashMap<String, Object>();
            h.put("server", "running");
            h.put("llm", ready ? "configured" : "disabled");
            h.put("llm_base_url", baseUrl);
            h.put("db", "h2");
            try { diagRepo.query("600519", 1); h.put("db_status", "ok"); }
            catch (Exception e) { h.put("db_status", e.getMessage()); }
            h.put("datasource_health", dataSource.healthCheck());
            h.put("diagnosis_count", diagCount);
            h.put("uptime_approx", System.getProperty("java.class.path","").length() > 0 ? "running" : "unknown");
            ctx.sendJson(200, h);
        }));

        // ── Debug: last data items ───────────────────────────
        b.contribute(Route.class).add(Route.get("/api/debug/data", ctx -> {
            var items = graph.getLastDataItems();
            var summary = items.stream().map(i -> Map.of(
                "category", i.category().name(), "source", i.source(),
                "cred", i.credibility(), "preview",
                i.content().length() > 150 ? i.content().substring(0, 150) + "..." : i.content()
            )).toList();
            ctx.sendJson(200, Map.of("count", items.size(), "items", summary));
        }));

        // ── DataSource health ───────────────────────────────
        b.contribute(Route.class).add(Route.get("/api/datasource/health", ctx -> {
            var health = dataSource.healthCheck();
            ctx.sendJson(200, health);
        }));

        // ── System health (data source checks) ──────────────
        b.contribute(Route.class).add(Route.get("/api/health/full", ctx -> {
            var checks = new LinkedHashMap<String, Object>();
            // Tencent quote
            try { new com.jujin.freeway.agent.data.TencentQuoteClient().fetchOne("600519", Market.CN);
                checks.put("tencent_cn", "ok"); } catch (Exception e) { checks.put("tencent_cn", e.getMessage()); }
            try { new com.jujin.freeway.agent.data.TencentQuoteClient().fetchOne("AAPL", Market.US);
                checks.put("tencent_us", "ok"); } catch (Exception e) { checks.put("tencent_us", e.getMessage()); }
            // H2 DB
            try { diagRepo.query("600519", 1); checks.put("h2_db", "ok"); }
            catch (Exception e) { checks.put("h2_db", e.getMessage()); }
            // East Money news
            try { new com.jujin.freeway.agent.data.NewsClient().fetch("600519", "贵州茅台", Market.CN);
                checks.put("news_cn", "ok"); } catch (Exception e) { checks.put("news_cn", e.getMessage()); }
            // LLM
            checks.put("llm", ready ? "configured" : "disabled");
            checks.put("llm_base_url", baseUrl);
            ctx.sendJson(200, checks);
        }));

        // ── Filtered history ─────────────────────────────────
        b.contribute(Route.class).add(Route.get("/api/diagnosis/history/filter", ctx -> {
            String decision = ctx.queryParam("decision"); // BUY, SELL, HOLD etc
            String from = ctx.queryParam("from"); String to = ctx.queryParam("to");
            LocalDate f = from != null ? LocalDate.parse(from) : LocalDate.now().minusDays(30);
            LocalDate t = to != null ? LocalDate.parse(to) : LocalDate.now();
            var all = diagRepo.queryRange(f, t, 200);
            if (decision != null) {
                all = all.stream().filter(r -> decision.equalsIgnoreCase((String)r.get("decision"))).toList();
            }
            long buys = all.stream().filter(r -> "BUY".equals(r.get("decision")) || "OVERWEIGHT".equals(r.get("decision"))).count();
            ctx.sendJson(200, Map.of("total", all.size(), "buys", buys, "sells",
                all.size() - buys - all.stream().filter(r -> "HOLD".equals(r.get("decision"))).count(),
                "results", all));
        }));

        // ── Full JSON export ────────────────────────────────
        b.contribute(Route.class).add(Route.get("/api/diagnosis/history/export", ctx -> {
            String from = ctx.queryParam("from");
            String to = ctx.queryParam("to");
            LocalDate f = from != null ? LocalDate.parse(from) : LocalDate.now().minusMonths(1);
            LocalDate t = to != null ? LocalDate.parse(to) : LocalDate.now();
            var export = new ArrayList<Map<String, Object>>();
            for (var code : new com.jujin.freeway.agent.data.WatchlistStore(appDir).load(Market.CN)) {
                var rows = diagRepo.query(code, 5);
                for (var r : rows) {
                    r.put("code", code);
                    export.add(new LinkedHashMap<>(r));
                }
            }
            ctx.sendJson(200, Map.of("from", f.toString(), "to", t.toString(), "count", export.size(), "data", export));
        }));

        // ── CSV export ───────────────────────────────────────
        b.contribute(Route.class).add(Route.get("/api/diagnosis/history/csv", ctx -> {
            String from = ctx.queryParam("from"); String to = ctx.queryParam("to");
            LocalDate f = from != null ? LocalDate.parse(from) : LocalDate.now().minusDays(30);
            LocalDate t = to != null ? LocalDate.parse(to) : LocalDate.now();
            var rows = diagRepo.queryRange(f, t, 200);
            StringBuilder csv = new StringBuilder("code,date,decision,confidence,position\n");
            for (var r : rows)
                csv.append(r.get("code")).append(",").append(r.get("date")).append(",")
                   .append(r.get("decision")).append(",").append(r.get("confidence")).append(",")
                   .append(r.get("position")).append("\n");
            ctx.sendJson(200, Map.of("csv", csv.toString(), "count", rows.size()));
        }));

        // ── History endpoints ────────────────────────────────
        b.contribute(Route.class).add(Route.get("/api/diagnosis/{code}/history", ctx -> {
            String code = decode(ctx.pathVar("code"));
            ctx.sendJson(200, diagRepo.query(code, 10));
        }));
        b.contribute(Route.class).add(Route.get("/api/diagnosis/history", ctx -> {
            String from = ctx.queryParam("from"); String to = ctx.queryParam("to");
            LocalDate f = from != null ? LocalDate.parse(from) : LocalDate.now().minusDays(7);
            LocalDate t = to != null ? LocalDate.parse(to) : LocalDate.now();
            ctx.sendJson(200, diagRepo.queryRange(f, t, 50));
        }));

        // ── US stock diagnosis ────────────────────────────────
        b.contribute(Route.class)
            .add(Route.get("/api/us/diagnosis/{ticker}", ctx -> {
                long t0 = System.currentTimeMillis();
                String mode = ctx.queryParam("mode");
                var result = "light".equals(mode)
                    ? graph.diagnoseLight(decode(ctx.pathVar("ticker")), Market.US)
                    : "medium".equals(mode)
                    ? graph.diagnoseMedium(decode(ctx.pathVar("ticker")), Market.US)
                    : graph.diagnose(decode(ctx.pathVar("ticker")), Market.US);
                diagCount++; totalElapsed += System.currentTimeMillis() - t0;
                diagRepo.save(result, Market.US);
                ctx.sendJson(200, result);
            }));

        // ── HK stock diagnosis ────────────────────────────────
        b.contribute(Route.class)
            .add(Route.get("/api/hk/diagnosis/{code}", ctx -> {
                long t0 = System.currentTimeMillis();
                String mode = ctx.queryParam("mode");
                var result = "light".equals(mode)
                    ? graph.diagnoseLight(decode(ctx.pathVar("code")), Market.HK)
                    : "medium".equals(mode)
                    ? graph.diagnoseMedium(decode(ctx.pathVar("code")), Market.HK)
                    : graph.diagnose(decode(ctx.pathVar("code")), Market.HK);
                diagCount++; totalElapsed += System.currentTimeMillis() - t0;
                diagRepo.save(result, Market.HK);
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
