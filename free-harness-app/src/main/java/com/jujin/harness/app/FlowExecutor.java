package com.jujin.harness.app;

import com.jujin.harness.market.DiagnosticContext;

import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * FlowDriver 的 DAG 分支执行器（审计 2026-11-19 S3-2 复核收口）——
 * <b>容器拥有的 IoC singleton</b>，不再是静态 AtomicReference：
 * 两个容器/两个 AppModule 实例各自持有独立执行器（多容器测试互不泄漏）；
 * {@code flow.driver.lifecycle} hook 在容器 stop 时 {@link #shutdownNow()}，
 * 未触发 stop 的容器随容器对象被 GC（无全局引用持有）。
 *
 * <p>MDC 快照传播（审计 F-28）：DAG fork 的分支任务继承 code/market/diagId——
 * 全链路日志归因成立，LLM token 记账按 run 归集（{@code HttpLlmClient} 依赖 diagId）。
 * shutdown()/shutdownNow() 委托真执行器（虚拟线程 per-task），isShutdown 可观测——
 * 生命周期断言（FlowDriverWiringTest）据此钉住。
 */
public final class FlowExecutor extends AbstractExecutorService {

    private final ExecutorService delegate = Executors.newVirtualThreadPerTaskExecutor();

    @Override
    public void execute(Runnable command) {
        var snap = DiagnosticContext.snapshot();
        delegate.execute(() -> {
            DiagnosticContext.restore(snap);
            try {
                command.run();
            } finally {
                DiagnosticContext.clear();
            }
        });
    }

    @Override public void shutdown() { delegate.shutdown(); }

    @Override public List<Runnable> shutdownNow() { return delegate.shutdownNow(); }

    @Override public boolean isShutdown() { return delegate.isShutdown(); }

    @Override public boolean isTerminated() { return delegate.isTerminated(); }

    @Override public boolean awaitTermination(long timeout, TimeUnit unit)
            throws InterruptedException {
        return delegate.awaitTermination(timeout, unit);
    }

    /** AutoCloseable 便利（hook stop 语义即 close）。 */
    @Override public void close() { shutdownNow(); }
}
