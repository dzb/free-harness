package com.jujin.harness.app.ops.handler;
import com.jujin.harness.app.web.HandlerSupport;
import static com.jujin.harness.market.DataUtils.pathVar;
import static com.jujin.harness.market.DataUtils.queryParam;

import com.jujin.harness.diagnosis.DiagnosisGraph;
import com.jujin.harness.diagnosis.memory.DiagnosisMemory;
import com.jujin.harness.market.Market;
import com.jujin.harness.diagnosis.LlmReadiness;
import com.jujin.freeway.http.HttpExchange;
import com.jujin.freeway.http.route.RouteHandler;
import com.jujin.freeway.ioc.annotation.Inject;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Memory management routes.
 */
public final class MemoryHandlers {

    private MemoryHandlers() {}

    /** GET /api/memory — list all memory entries. */
    public static final class MemoryList implements RouteHandler {
        private final DiagnosisMemory memory;
        public MemoryList(@Inject DiagnosisMemory memory) { this.memory = memory; }
        @Override public void handle(HttpExchange ctx) throws Exception {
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

    /** GET /api/memory/calibration — diagnosis outcome/calibration ledger (descriptive). */
    public static final class MemoryCalibration implements RouteHandler {
        private final DiagnosisMemory memory;
        public MemoryCalibration(@Inject DiagnosisMemory memory) { this.memory = memory; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            int limit = 100;
            String raw = queryParam(ctx, "limit");
            if (raw != null && !raw.isBlank()) {
                try { limit = Integer.parseInt(raw.strip()); } catch (NumberFormatException ignored) { }
            }
            ctx.sendJson(200, memory.calibrationLedger(limit));
        }
    }

    /**
     * GET /api/memory/stats — 长期记忆观测面（memory-design §4 M3）：
     * 类型存量 / principal 分布 / hits 榜 / 过期未清存量。
     * 注意与 {@link MemoryList} 区分：那是 DiagnosisMemory（诊股复盘），
     * 这里是 MemoryStore（长期沉淀）。
     */
    public static final class MemoryStoreStats implements RouteHandler {
        private final com.jujin.harness.infra.memory.MemoryStore store;
        public MemoryStoreStats(@Inject com.jujin.harness.infra.memory.MemoryStore store) {
            this.store = store;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            ctx.sendJson(200, store.stats());
        }
    }

    /** GET /api/memory/{code} — view a single memory entry. */
    public static final class MemoryGet implements RouteHandler {
        private final DiagnosisMemory memory;
        public MemoryGet(@Inject DiagnosisMemory memory) { this.memory = memory; }
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = pathVar(ctx, "code").toUpperCase();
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
        private final DiagnosisGraph graph;
        private final LlmReadiness llm;
        public MemoryReflect(@Inject DiagnosisMemory memory, @Inject DiagnosisGraph graph, @Inject LlmReadiness llm) {
            this.llm = llm;
            this.memory = memory; this.graph = graph;
        }
        @Override public void handle(HttpExchange ctx) throws Exception {
            if (!HandlerSupport.requireLlm(ctx, llm)) return;
            String code = pathVar(ctx, "code").toUpperCase();
            String marketStr = queryParam(ctx, "market");
            String investStyle = queryParam(ctx, "investStyle");
            Market market = marketStr != null ? Market.parse(marketStr) : Market.detect(code);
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
        @Override public void handle(HttpExchange ctx) throws Exception {
            String code = pathVar(ctx, "code").toUpperCase();
            String investStyle = queryParam(ctx, "investStyle");
            boolean existed = memory.deleteEntry(code, investStyle);
            if (existed) ctx.sendJson(200, Map.of("message", "Deleted memory for " + code));
            else ctx.sendJson(404, Map.of("error", "No memory entry for " + code));
        }
    }
}
