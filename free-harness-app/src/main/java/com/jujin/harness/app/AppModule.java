package com.jujin.harness.app;

import com.jujin.freeway.http.filter.ErrorMapper;
import com.jujin.freeway.http.filter.HealthCheck;
import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.http.staticfile.StaticResourceMount;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.RuntimeHook;

/**
 * 应用门面模块 — 顶层横切面：错误映射、健康检查、静态前端、metrics、运行时描述交付、
 * 以及 FlowDriver 执行器（{@link FlowExecutor}——执行基础设施归 app 层，S3-2）。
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

    @Override
    public void bind(Binder binder) {
        // ── MetricsCollector ────────────────────────────────────
        binder.bind(MetricsCollector.class).to(MetricsCollector.class);
        binder.contribute(Route.class).add(Route.get("/api/metrics", MetricsHandler.class));

        // ── FlowDriver 执行器（审计 2026-11-19 S3-2：执行基础设施归 app 层）──
        // DAG 并行（7 分析师/辩论 fork）的虚拟线程执行器 + MDC 快照传播（诊断日志
        // 全链路归因 + HttpLlmClient 按 diagId 归集 token）。
        // 约束：FlowDriver@default 全容器**只允许一个贡献者**（两个都贡献 =
        // Duplicate id 启动失败——FlowDriverWiringTest 钉死）。freeway 引擎对
        // contributed "default" 只 warn + putAll 覆盖（无内置 seed 贡献）。
        // 执行器是**容器拥有的 IoC singleton**（FlowExecutor）——非静态引用：
        // 多容器各自独立、stop 关闭、无全局泄漏（S3-2 复核收口）。
        binder.bind(FlowExecutor.class).to(FlowExecutor.class);
        // 后台 detached 工作的共享虚拟线程执行器（run_diagnosis / 子代理任务）：
        // 容器拥有、stop 时中断；不允许入口每次调用 newVirtualThreadPerTaskExecutor。
        binder.bind(BackgroundExecutor.class).to(BackgroundExecutor.class);
        binder.contribute(RuntimeHook.class).add("background.executor.lifecycle", new RuntimeHook() {
            @Override public void start(com.jujin.freeway.ioc.Container c) { }
            @Override public void stop(com.jujin.freeway.ioc.Container c) {
                c.get(BackgroundExecutor.class).shutdownNow();
                LOG.info("Background executor closed");
            }
        });
        binder.contribute(com.jujin.freeway.flow.FlowDriver.class).addDeferred("default",
            c -> new com.jujin.freeway.flow.FlowDriverDefault(c, c.get(FlowExecutor.class)));
        binder.contribute(RuntimeHook.class).add("flow.driver.lifecycle", new RuntimeHook() {
            @Override public void start(com.jujin.freeway.ioc.Container c) { }
            @Override public void stop(com.jujin.freeway.ioc.Container c) {
                c.get(FlowExecutor.class).shutdownNow();   // DAG 任务中断即中止，JVM 停机语义
                LOG.info("FlowDriver executor closed");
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
                if (ex instanceof com.jujin.harness.factor.dsl.FactorDslRegistry.RegistryCorrupt) {
                    LOG.warn("Factor DSL registry unavailable: {}", ex.getMessage());
                    return java.util.Optional.of(com.jujin.freeway.http.ErrorResponse.of(
                        com.jujin.freeway.http.HttpStatus.INTERNAL_ERROR,
                        "store_error", "factor registry unavailable"));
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

        // ── 全局 /api/** 传输鉴权（loopback 信任；非 loopback 需 Bearer token）──
        binder.contribute(com.jujin.freeway.http.filter.HttpFilter.class)
            .addDeferred("api-auth", c -> {
                try {
                    return new ApiAuthFilter(c.get(com.jujin.harness.app.ops.AdminAuth.class));
                } catch (RuntimeException noOpsModule) {
                    return new ApiAuthFilter(null);
                }
            });

        // ── /api/** 未命中 → JSON 404（不落 SPA fallback）──
        // 静态挂载的 SPA fallback 会把 index.html 当 200 返回：前端深链（/chat）需要它，
        // 但 API 路径拿到 HTML 会表现成"空数据"而不是报错（诊断历史页就这样静默坏了很久）。
        // 用过滤器而不是通配路由：框架的路由 trie 禁止在已有字面量子节点的节点下注册
        // 通配参数（`/api/{path:.*}` 会直接启动失败），而过滤器包在静态挂载与路由分发之外，
        // 可以在任何分发发生前按 RouteIndex 判定"这条路径是否有任何方法注册过"。
        binder.contribute(com.jujin.freeway.http.filter.HttpFilter.class)
            .addDeferred("api-not-found", c -> new ApiNotFoundFilter(c));

        // ── CSRF/同源守卫（P1）──
        // 无认证的 loopback 服务：浏览器跨站写请求（text/plain 简单请求）必须拦，
        // 不能只靠 CORS（CORS 只挡读响应，不挡写副作用）。
        binder.contribute(com.jujin.freeway.http.filter.HttpFilter.class)
            .addDeferred("csrf", c -> new CsrfFilter());

        // ── chat 端点传输鉴权（非 loopback 需 admin token）──
        binder.contribute(com.jujin.freeway.http.filter.HttpFilter.class)
            .addDeferred("chat-auth", c -> {
                try {
                    return new ChatAuthFilter(c.get(com.jujin.harness.app.ops.AdminAuth.class));
                } catch (RuntimeException noOpsModule) {
                    // 部分模块容器（无 OpsModule）没有 AdminAuth，也没有 chat 路由；
                    // 过滤器保持直通，避免单模块装配测试被意外阻塞。
                    return new ChatAuthFilter(null);
                }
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
}
