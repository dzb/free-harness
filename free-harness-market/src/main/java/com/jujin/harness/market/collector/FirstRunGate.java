package com.jujin.harness.market.collector;

/**
 * 首启让路闸（docs/first-run.md §6）。
 *
 * <p>首启快速流程未完成时，全市场自动任务（首次自举 / 启动自愈 / warmup 全量 K 线补齐）
 * 必须让位：它们会长时间占住 {@link DataBackfillService}（单飞），而 /setup 的
 * 「开始准备」只有 10 只 × 1 年，分钟级就能完成。让路后由
 * {@code BackgroundBackfillService} 在 ready 之后接管全量。
 *
 * <p>由 app 层在容器启动前根据 {@code runtime/boot.json} 设置；未设置时默认 false，
 * 不影响单模块运行与测试。用静态字段而非系统属性：审计 F2 约定不往 JVM 全局属性里
 * 塞运行态默认值（同进程后续容器/测试会继承）。
 */
public final class FirstRunGate {

    private static volatile boolean pending;

    private FirstRunGate() { }

    /** true = 首启未完成，全市场自动任务应让路。 */
    public static boolean pending() {
        return pending;
    }

    public static void setPending(boolean value) {
        pending = value;
    }
}
