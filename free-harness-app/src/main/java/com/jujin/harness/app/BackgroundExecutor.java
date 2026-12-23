package com.jujin.harness.app;

import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Container-owned virtual-thread executor for detached app work (run_diagnosis
 * background run, subagent tasks). The AppModule lifecycle hook calls
 * {@link #shutdownNow()} on stop; no per-call executor can leak past the container.
 */
public final class BackgroundExecutor extends AbstractExecutorService {

    private final ExecutorService delegate = Executors.newVirtualThreadPerTaskExecutor();

    @Override public void execute(Runnable command) { delegate.execute(command); }
    @Override public void shutdown() { delegate.shutdown(); }
    @Override public List<Runnable> shutdownNow() { return delegate.shutdownNow(); }
    @Override public boolean isShutdown() { return delegate.isShutdown(); }
    @Override public boolean isTerminated() { return delegate.isTerminated(); }
    @Override public boolean awaitTermination(long timeout, TimeUnit unit)
            throws InterruptedException {
        return delegate.awaitTermination(timeout, unit);
    }

    /** Container stop semantic = interrupt all still-running detached work. */
    @Override public void close() { shutdownNow(); }
}
