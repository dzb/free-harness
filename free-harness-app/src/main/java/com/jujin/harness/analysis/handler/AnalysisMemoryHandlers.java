package com.jujin.harness.analysis.handler;

import com.jujin.harness.analyst.AnalyseGraph;
import com.jujin.harness.analyst.memory.DiagnosisMemory;
import com.jujin.harness.data.DataUtils;
import com.jujin.harness.data.Market;
import com.jujin.harness.analyst.LlmReadiness;
import com.jujin.freeway.http.HttpContext;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.LinkedHashMap;
import java.util.Map;
import static com.jujin.harness.analysis.handler.AnalysisSerialization.Serialize.decode;
import static com.jujin.harness.data.DataUtils.pathVar;
import static com.jujin.harness.data.DataUtils.queryParam;


/**
 * Memory management routes.
 */
public final class AnalysisMemoryHandlers {

    private AnalysisMemoryHandlers() {}

    /** GET /api/memory — list all memory entries. */
    public static final class MemoryList implements RouteHandler {
        private final DiagnosisMemory memory;
        public MemoryList(@Inject DiagnosisMemory memory) { this.memory = memory; }
        @Override public void handle(HttpContext ctx) throws Exception {
            var list = memory.listEntries().stream().map(e -> {
                var m = new LinkedHashMap<String, Object>();
                m.put("ticker", e.ticker()); m.put("investStyle", e.investStyle());
                m.put("market", e.market());
                m.put("date", e.date()); m.put("decision", e.decision());
                m.put("confidence", e.confidence()); m.put("pending", e.pending());
                m.put("rawReturn", e.rawReturn() != null ? e.rawReturn() : "");
                m.put("alphaReturn", e.alphaReturn() != null ? e.alphaReturn() : "");
                m.put("holdingDays", e.holdingDays() != null ? e.holdingDays() : "");
                m.put("reflection", e.reflection() != null ? e.reflection() : "");
                return m;
            }).toList();
            ctx.sendJson(200, Map.of("count", list.size(), "entries", list));
        }
    }

    /** GET /api/memory/{code} — view a single memory entry. */
    public static final class MemoryGet implements RouteHandler {
        private final DiagnosisMemory memory;
        public MemoryGet(@Inject DiagnosisMemory memory) { this.memory = memory; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = decode(pathVar(ctx, "code")).toUpperCase();
            String investStyle = queryParam(ctx, "investStyle");
            var entry = memory.getEntry(code, investStyle);
            if (entry == null) {
                ctx.sendJson(404, Map.of("error", "No memory entry for " + code));
                return;
            }
            var m = new LinkedHashMap<String, Object>();
            m.put("ticker", entry.ticker()); m.put("investStyle", entry.investStyle());
            m.put("date", entry.date());
            m.put("decision", entry.decision()); m.put("confidence", entry.confidence());
            m.put("position", entry.position()); m.put("reasoning", entry.reasoning());
            m.put("pending", entry.pending());
            m.put("rawReturn", entry.rawReturn() != null ? entry.rawReturn() : "");
            m.put("alphaReturn", entry.alphaReturn() != null ? entry.alphaReturn() : "");
            m.put("holdingDays", entry.holdingDays() != null ? entry.holdingDays() : "");
            m.put("reflection", entry.reflection() != null ? entry.reflection() : "");
            ctx.sendJson(200, m);
        }
    }

    /** POST /api/memory/{code}/reflect — manually trigger reflection on pending entry. */
    public static final class MemoryReflect implements RouteHandler {
        private final DiagnosisMemory memory;
        private final AnalyseGraph graph;
        private final LlmReadiness llm;
        public MemoryReflect(@Inject DiagnosisMemory memory, @Inject AnalyseGraph graph, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.memory = memory; this.graph = graph;
        }
        @Override public void handle(HttpContext ctx) throws Exception {
            if (!llm.ready()) { ctx.sendJson(503, LlmReadiness.HELP); return; }
            String code = decode(pathVar(ctx, "code")).toUpperCase();
            String marketStr = queryParam(ctx, "market");
            String investStyle = queryParam(ctx, "investStyle");
            Market market = marketStr != null ? Market.valueOf(marketStr.toUpperCase()) : Market.detect(code);
            var pending = memory.getEntry(code, investStyle);
            if (pending == null) {
                ctx.sendJson(404, Map.of("error", "No memory entry for " + code));
                return;
            }
            if (!pending.pending()) {
                ctx.sendJson(200, Map.of("message", "Already resolved", "entry", Map.of(
                    "ticker", pending.ticker(), "rawReturn", pending.rawReturn(),
                    "reflection", pending.reflection())));
                return;
            }
            graph.resolvePending(code, market, pending, pending.investStyle());
            var resolved = memory.getEntry(code, pending.investStyle());
            ctx.sendJson(200, Map.of("message", "Reflection complete",
                "rawReturn", resolved != null ? resolved.rawReturn() : "N/A",
                "alphaReturn", resolved != null ? resolved.alphaReturn() : "N/A",
                "reflection", resolved != null ? resolved.reflection() : "N/A"));
        }
    }

    /** DELETE /api/memory/{code} — remove a memory entry. */
    public static final class MemoryDelete implements RouteHandler {
        private final DiagnosisMemory memory;
        public MemoryDelete(@Inject DiagnosisMemory memory) { this.memory = memory; }
        @Override public void handle(HttpContext ctx) throws Exception {
            String code = decode(pathVar(ctx, "code")).toUpperCase();
            String investStyle = queryParam(ctx, "investStyle");
            boolean existed = memory.deleteEntry(code, investStyle);
            if (existed) ctx.sendJson(200, Map.of("message", "Deleted memory for " + code));
            else ctx.sendJson(404, Map.of("error", "No memory entry for " + code));
        }
    }
}
