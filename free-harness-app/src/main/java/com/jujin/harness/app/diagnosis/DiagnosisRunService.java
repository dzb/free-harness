package com.jujin.harness.app.diagnosis;

import com.jujin.harness.diagnosis.DiagnosisGraph;
import com.jujin.harness.diagnosis.DiagnosisEvent;
import com.jujin.harness.diagnosis.DiagnosisFingerprint;
import com.jujin.harness.diagnosis.DiagnosisResult;
import com.jujin.harness.diagnosis.evidence.AnalysisEvidencePack;
import com.jujin.harness.diagnosis.InvestStyleProfile;
import com.jujin.harness.diagnosis.dag.PipelineContract;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.market.Market;
import com.jujin.freeway.ioc.annotation.Inject;

import java.util.Map;
import java.util.Optional;

/**
 * 诊断执行流水线 — "指纹 → 当日缓存 → 在途守卫 → light/full 分派 → 落账本" 的唯一实现。
 *
 * <p>此前这段在四个入口各写一遍（HTTP 非流式 / HTTP SSE / rerun / scheduler 自动诊断），
 * 其中 DiagnosisHandlers 内两份近乎逐字（审计 2026-11-15 重复清理）。漂移风险真实
 * 存在过：mode 漏进指纹导致 light 结果喂给 full 请求。
 *
 * <p>各入口只负责：解析参数 → 调本服务 → 把结果渲染成 JSON / SSE / 日志。
 *
 * @see #run(Request) 带缓存查询；Request.useCache=false 跳过缓存（rerun / 定时任务）
 */
public final class DiagnosisRunService {

    private final DiagnosisGraph graph;
    private final JsonlDiagnosisStore store;
    private final DiagnosisFingerprint freshness;

    private final com.jujin.harness.diagnosis.PmLoopDiagnosis pmLoop;
    private final AnalysisEvidenceService evidenceService;

    @Inject
    public DiagnosisRunService(DiagnosisGraph graph, JsonlDiagnosisStore store,
                               DiagnosisFingerprint freshness,
                               com.jujin.harness.diagnosis.PmLoopDiagnosis pmLoop,
                               AnalysisEvidenceService evidenceService) {
        this.graph = graph;
        this.store = store;
        this.freshness = freshness;
        this.pmLoop = pmLoop;
        this.evidenceService = evidenceService;
    }

    /** 执行结果：命中缓存（cached 非空）或新跑（result 非空）。 */
    public record Outcome(Optional<Map<String, Object>> cached, DiagnosisResult result) {
        public boolean isCached() { return cached.isPresent(); }
    }

    /** 在途守卫失败（同代码/风格/模式正在执行）。 */
    public static final class InFlightException extends RuntimeException {
        public InFlightException(String message) { super(message); }
    }

    /**
     * Canonical diagnosis mode: quick/pm/pm-loop are the same PM-orchestrated quick path;
     * light/full (and unknown) follow PipelineContract (unknown -> full).
     */
    public static String canonicalMode(String mode) {
        if (mode != null) {
            String m = mode.strip().toLowerCase(java.util.Locale.ROOT);
            if ("quick".equals(m) || "pm".equals(m) || "pm-loop".equals(m)) return "pm-loop";
        }
        return PipelineContract.normalizeMode(mode);
    }

    /** 入参（避免长参数列表）。 */
    public record Request(Market market, String code, InvestStyleProfile style, String mode,
                          String account, DiagnosisEvent.Listener listener, String attachmentText,
                          boolean useCache,
                          java.util.List<String> imageDataUrls,
                          java.util.function.Consumer<com.jujin.harness.agent.runner.AgentRunner.ToolUse> toolObserver) {
        public Request {
            mode = canonicalMode(mode);
        }

        /** 兼容构造（无工具观察者——chat 同步路径用）。 */
        public Request(Market market, String code, InvestStyleProfile style, String mode,
                       String account, DiagnosisEvent.Listener listener, String attachmentText,
                       boolean useCache) {
            this(market, code, style, mode, account, listener, attachmentText, useCache,
                null, null);
        }

        /** 兼容构造（带工具观察者、无图片）。 */
        public Request(Market market, String code, InvestStyleProfile style, String mode,
                       String account, DiagnosisEvent.Listener listener, String attachmentText,
                       boolean useCache,
                       java.util.function.Consumer<com.jujin.harness.agent.runner.AgentRunner.ToolUse> toolObserver) {
            this(market, code, style, mode, account, listener, attachmentText, useCache,
                null, toolObserver);
        }

        /** Copy with cache lookup disabled; all other fields preserved. */
        public Request withoutCache() {
            return new Request(market, code, style, mode, account, listener, attachmentText, false,
                imageDataUrls, toolObserver);
        }
    }

    /**
     * 跑一次诊断。缓存命中直接返回（不触发飞行守卫、不重跑）。
     *
     * @throws InFlightException 同 (market,code,style,mode) 已有在跑
     */
    public Outcome run(Request req) {
        // 维护窗口（DataPack 导入）内拒绝发起新诊断——避免与换库竞争
        try {
            return com.jujin.harness.app.ops.MaintenanceGuard.withLease(
                "诊断 " + req.code() + "/" + req.mode(), () -> runUnderLease(req));
        } catch (com.jujin.harness.app.ops.MaintenanceGuard.MaintenanceRejectedException e) {
            throw e;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("诊断执行失败: " + e.getMessage(), e);
        }
    }

    /** Force a fresh run: skip cache lookup, but still take InFlight/Progress and persist. */
    public Outcome runFresh(Request req) {
        return run(req.withoutCache());
    }

    /** Default diagnosis style from the graph (same source as graph diagnostics). */
    public String defaultStyleId() { return graph.defaultStyleId(); }

    private Outcome runUnderLease(Request req) {
        String styleId = req.style().id();
        if (req.useCache()) {
            var cached = findCached(req, styleId);
            if (cached.isPresent()) return new Outcome(cached, null);
        }
        String flight = com.jujin.harness.diagnosis.DiagnosisInFlight.key(
            req.market().name(), req.code(), styleId, req.mode());
        if (!com.jujin.harness.diagnosis.DiagnosisInFlight.begin(
                req.market().name(), req.code(), styleId, req.mode())) {
            throw new InFlightException("同代码/风格/模式的诊断正在执行中，未重复触发");
        }
        var progress = com.jujin.harness.diagnosis.DiagnosisProgressRegistry.begin(
            req.market().name(), req.code(), styleId, req.mode(), graph.timeoutMs());
        com.jujin.harness.diagnosis.DiagnosisProgressRegistry.bindThread(progress);
        DiagnosisEvent.Listener effectiveListener = event -> {
            com.jujin.harness.diagnosis.DiagnosisProgressRegistry.record(progress, event);
            if (req.listener() != null) req.listener().onEvent(event);
        };
        try {
            // 宿主先固定本轮量化证据：LLM 只解释，不重算。失败降级为带 flag 的空包。
            AnalysisEvidencePack evidence = null;
            if (evidenceService != null) {
                try {
                    evidence = evidenceService.build(req.code(), req.market(), styleId);
                } catch (Exception e) {
                    org.slf4j.LoggerFactory.getLogger(DiagnosisRunService.class)
                        .warn("diagnosis evidence build failed for {}: {}", req.code(), e.getMessage());
                }
            }
            // quick（pm-loop）分支（2026-11-17 收口）：此前 DiagnosisHandlers 与
            // ChatAgent 各自直调 pmLoop.diagnose——防重有（InFlight）、但账本落盘
            // 与格式化各写各的（chat 完全不落账本）。统一走本服务。
            // 审计 2026-11-18 P0-2 护栏（保留落账语义，用户已确认）：
            // ① 落账带指纹——同日 quick 二跑按指纹去重（旧实现无指纹，新结果被静默吞）；
            // ② 图片透传——看图诊股（Request.imageDataUrls → PM 循环多模态 parts）；
            // ③ 正式序列隔离——existsToday/loadToday 已排除 pm-loop 条目（JsonlDiagnosisStore）。
            if ("pm-loop".equals(req.mode())) {
                var result = pmLoop.diagnose(req.code(), req.market(),
                    req.style().toContext(), effectiveListener,
                    req.imageDataUrls(), req.attachmentText(), req.toolObserver(), req.account());
                if (evidence != null) result = result.withEvidencePack(evidence);
                store.save(result, req.market(), styleId, fingerprint(req).orElse(null));
                com.jujin.harness.diagnosis.DiagnosisProgressRegistry.finish(
                    progress, "succeeded", null);
                return new Outcome(Optional.empty(), result);
            }
            var result = PipelineContract.MODE_LIGHT.equals(req.mode())
                ? graph.diagnoseLight(req.code(), req.market(), effectiveListener, styleId,
                    req.account(), req.attachmentText(), evidence)
                : graph.diagnose(req.code(), req.market(), effectiveListener, styleId,
                    req.account(), req.attachmentText(), evidence);
            store.save(result, req.market(), styleId, fingerprint(req).orElse(null));
            // 落账之后再发 result：ChatAgent 的深度诊断补写/客户端刷新依赖账本已可见。
            if (req.listener() != null) req.listener().onEvent(DiagnosisEvent.result(result));
            com.jujin.harness.diagnosis.DiagnosisProgressRegistry.finish(
                progress, "succeeded", null);
            return new Outcome(Optional.empty(), result);
        } catch (RuntimeException | Error e) {
            String state = progress.cancelRequested() ? "cancelled" : "failed";
            String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            com.jujin.harness.diagnosis.DiagnosisProgressRegistry.finish(progress, state, msg);
            if (progress.cancelRequested()) Thread.interrupted(); // 清掉取消中断标志
            throw e;
        } finally {
            com.jujin.harness.diagnosis.DiagnosisInFlight.end(
                req.market().name(), req.code(), styleId, req.mode());
        }
    }

    /** 查当日缓存（指纹对齐后命中才返回）。 */
    public Optional<Map<String, Object>> findCached(Request req, String styleId) {
        // 2026-11-18 修复 A2 回归：缓存命中按 mode 对齐 orchestration 过滤——
        // quick(pm-loop) 的缓存条目带编排标记，FORMAL 过滤会把它排除导致
        // quick 缓存永不命中（每次对话都重跑）；DAG 缓存保持 FORMAL。
        boolean formalOnly = !"pm-loop".equals(req.mode());
        return fingerprint(req).flatMap(fp ->
            store.findCached(req.code(), req.market(), styleId, fp, formalOnly));
    }

    /** 该 run 配置的缓存指纹（dag json + 轮数 + 模式 + 风格；dagJson 缺失时 empty）。 */
    public Optional<String> fingerprint(Request req) {
        String dagJson = graph.getDagJson();
        if (dagJson == null) return Optional.empty();
        String context = "account=" + (req.account() == null ? "" : req.account())
            + "|attachment=" + com.jujin.harness.diagnosis.DiagnosisFingerprint.sha256(
                req.attachmentText() == null ? "" : req.attachmentText())
            + "|images=" + com.jujin.harness.diagnosis.DiagnosisFingerprint.sha256(
                req.imageDataUrls() == null ? "" : String.join(",", req.imageDataUrls()));
        return freshness.fingerprint(req.code(), req.market(), req.style(), req.mode(), dagJson,
            graph.debateRounds(), graph.riskRounds(), context);
    }

    /** 整跑墙钟预算（毫秒），与 DiagnosisGraph 的 DIAGNOSIS_TIMEOUT_MINUTES 同源。 */
    public long timeoutMs() { return graph.timeoutMs(); }
}
