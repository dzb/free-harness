package com.jujin.harness.app;

import com.jujin.freeway.http.filter.ErrorMapper;
import com.jujin.freeway.http.filter.HealthCheck;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.http.staticfile.StaticResourceMount;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;

/**
 * 应用门面模块 — 顶层横切面：错误映射、健康检查、静态前端、metrics、运行时描述交付。
 *
 * <p>审计 2026-11-19 S1 拆分：chat → {@code ChatModule}、profile → {@code ProfileModule}、
 * SSE/EventBus 桥 → {@code EventStreamModule}（各自路由面/生命周期独立可测）。
 * 本模块只保留"对整个应用生效、不属于任何域"的关注点。
 */
public final class AppModule implements ModuleEx {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(AppModule.class);

    private static final String STARTED_AT = java.time.Instant.now().toString();
    private static final int PID = (int) ProcessHandle.current().pid();

    /** F4：FlowDriver 执行器引用（driver 惰性创建，stop 时关闭）。 */
    private static final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ExecutorService>
        FLOW_EXECUTOR = new java.util.concurrent.atomic.AtomicReference<>();

    @Override
    public void bind(Binder binder) {
        // ── MetricsCollector ────────────────────────────────────
        binder.bind(MetricsCollector.class).to(MetricsCollector.class);
        binder.contribute(Route.class).add(Route.get("/api/metrics", MetricsHandler.class));

        // ── FlowDriver 执行器（审计 2026-11-19 S3-2：执行基础设施归 app 层）──
        // DAG 并行（7 分析师/辩论 fork）的虚拟线程执行器；MDC 快照传播由包装器保证
        // （诊断日志全链路归因 + HttpLlmClient 按 diagId 归集 token）。
        // 约束：FlowDriver@default 全容器**只允许一个贡献者**（两个都贡献 =
        // Duplicate id 启动失败——FlowDriverWiringTest 钉死）。freeway 引擎对
        // contributed "default" 只 warn + putAll 覆盖（无内置 seed 贡献）。
        // executor 落静态引用，RuntimeHook.stop 关闭。
        binder.contribute(com.jujin.freeway.flow.FlowDriver.class).addDeferred("default",
            c -> {
                var ex = mdcPropagating();
                FLOW_EXECUTOR.set(ex);
                return new com.jujin.freeway.flow.FlowDriverDefault(c, ex);
            });
        binder.contribute(RuntimeHook.class).add("flow.driver.lifecycle", new RuntimeHook() {
            @Override public void start(com.jujin.freeway.ioc.Container c) { }
            @Override public void stop(com.jujin.freeway.ioc.Container c) {
                var ex = FLOW_EXECUTOR.getAndSet(null);
                if (ex != null) {
                    ex.shutdownNow();   // DAG 任务中断即中止（LLM 调用响应中断），JVM 停机语义
                    LOG.info("FlowDriver executor closed");
                }
            }
        });

        // ── 统一错误处理：ErrorHandler（替代旧 ExceptionMapper）──
        // 响应只回固定文案，不泄漏内部异常消息（路径/DB/上游细节），详情进日志
        binder.contribute(ErrorMapper.class)
            .add(ErrorMapper.defaults())
            // Bad params (missing path var, invalid enum, …) → 400 with a fixed
            // body. Details go to the log only — never echo internals (R4).
            // 2.0.0 契约：mapper 只「映射」不写响应 —— 返回 ErrorResponse，服务器统一写出。
            .add(ex -> {
                if (ex instanceof IllegalArgumentException) {
                    LOG.warn("Bad request: {}", ex.toString());
                    return java.util.Optional.of(com.jujin.freeway.http.ErrorResponse.of(
                        com.jujin.freeway.http.HttpStatus.BAD_REQUEST, "bad_request", "bad request"));
                }
                return java.util.Optional.empty();
            })
            .add(ex -> {
                LOG.error("Unhandled error in HTTP handler", ex);
                return java.util.Optional.of(com.jujin.freeway.http.ErrorResponse.of(
                    com.jujin.freeway.http.HttpStatus.INTERNAL_ERROR,
                    "internal_error", "internal error"));
            });

        // ── Health checks (aggregated at /healthz by HealthFilter) ──
        // freeway 2.0.0 agentic API：运行时描述交付（绑定在 OpsModule——路由面在同处）
        binder.contribute(RuntimeHook.class).add("app.runtime.info", new RuntimeHook() {
            @Override public void start(com.jujin.freeway.ioc.Container c) {
                c.get(RuntimeInfoService.class).attach(c);
            }
            @Override public void stop(com.jujin.freeway.ioc.Container c) { }
        });

        binder.contribute(HealthCheck.class).add("server", () -> {
            var rt = Runtime.getRuntime();
            long usedMb = (rt.totalMemory() - rt.freeMemory()) / 1024 / 1024;
            long maxMb = rt.maxMemory() / 1024 / 1024;
            String detail = "startedAt=" + STARTED_AT + " pid=" + PID + " uptime="
                + java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime() / 1000 + "s"
                + " memory=" + usedMb + "/" + maxMb + "MB";
            // 审计 2026-11-18 P2-2：detail 此前拼好即弃（HealthResult.ok() 无参），
            // /healthz 看不到内存态势；内存 >90% 上限判 unhealthy。
            if (maxMb > 0 && usedMb > maxMb * 9 / 10) {
                return com.jujin.freeway.http.HealthResult.unhealthy(detail + " heap>90%");
            }
            return new com.jujin.freeway.http.HealthResult(true, detail);
        });

        // ── Static frontend ─────────────────────────────────
        // withSpaFallback（freeway 2.0.0）：history-mode 深链（/chat 等）在静态与
        // 路由链都未命中时回退本 mount 的 index.html；带扩展名的缺失仍 404，
        // 路由命中（/api/*）优先。取代 1.5.8 时代的 6 条手写深链路由。
        binder
            .contribute(StaticResourceMount.class)
            .add(
                StaticResourceMount.classpath("/", "/frontend")
                    .withRouteFallback(true)
                    .withSpaFallback(true)
            );
    }


    /**
     * FlowDriver 执行器包装（审计 F-28）：把提交线程的 MDC 快照传播到任务线程。
     * DAG fork 的分支任务由此继承 code/market/diagId — 全链路日志归因成立，
     * LLM token 记账也得以按 run 归集（{@code HttpLlmClient} 依赖 diagId）。
     * shutdown()/shutdownNow() 委托真执行器——RuntimeHook.stop 可关。
     */
    private static java.util.concurrent.ExecutorService mdcPropagating() {
        var delegate = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        return new java.util.concurrent.AbstractExecutorService() {
            @Override public void execute(Runnable command) {
                var snap = com.jujin.harness.market.DiagnosticContext.snapshot();
                delegate.execute(() -> {
                    com.jujin.harness.market.DiagnosticContext.restore(snap);
                    try {
                        command.run();
                    } finally {
                        com.jujin.harness.market.DiagnosticContext.clear();
                    }
                });
            }
            @Override public void shutdown() { delegate.shutdown(); }
            @Override public java.util.List<Runnable> shutdownNow() { return delegate.shutdownNow(); }
            @Override public boolean isShutdown() { return delegate.isShutdown(); }
            @Override public boolean isTerminated() { return delegate.isTerminated(); }
            @Override public boolean awaitTermination(long timeout, java.util.concurrent.TimeUnit unit)
                    throws InterruptedException {
                return delegate.awaitTermination(timeout, unit);
            }
        };
    }
}
