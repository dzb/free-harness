package com.jujin.harness.app.chat.loop;

import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** 测试用同步执行器：记录执行次数，stop 后拒绝新任务（模拟容器 stop）。 */
final class TestExecutors {

    static Direct direct() {
        return new Direct();
    }

    static final class Direct extends AbstractExecutorService {
        final AtomicInteger executions = new AtomicInteger();
        private volatile boolean shutdown;

        @Override public void execute(Runnable command) {
            if (shutdown) throw new RejectedExecutionException("stopped");
            executions.incrementAndGet();
            command.run();
        }

        @Override public void shutdown() {
            shutdown = true;
        }

        @Override public List<Runnable> shutdownNow() {
            shutdown = true;
            return List.of();
        }

        @Override public boolean isShutdown() {
            return shutdown;
        }

        @Override public boolean isTerminated() {
            return shutdown;
        }

        @Override public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }
    }

    private TestExecutors() {}
}
