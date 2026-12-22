package com.jujin.harness.market.analytics;

import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 分析层「按需预热」入口。
 *
 * <p>重计算入口（回测/批量评分/因子运行/全市场筛选）在开始前调用
 * {@link #request(String)}；应用装配时由 app 层注册的监听器把请求交给
 * {@code AnalyticsExportService}，检查分析层是否缺失/过期并异步触发增量导出。
 *
 * <p>market/strategy 不能反向依赖 app：这里只放一个进程内回调。未装配（单测、
 * 精简容器）时 listener 为 null，调用完全 no-op；listener 抛错也不会影响业务请求。
 */
public final class AnalyticsWarmup {

    private static final Logger LOG = LoggerFactory.getLogger(AnalyticsWarmup.class);

    private static volatile Consumer<String> listener;

    private AnalyticsWarmup() {}

    /** 装配期注册（app OpsModule 的 RuntimeHook.start）。 */
    public static void register(Consumer<String> l) {
        listener = l;
    }

    /** 仅当当前 listener 就是传入实例时清除（避免清掉别的容器）。 */
    public static void unregister(Consumer<String> l) {
        if (listener == l) listener = null;
    }

    /**
     * 请求一次按需预热检查。永远快速返回且不抛异常；真正的导出在后台线程。
     *
     * @param reason 入口名（日志/状态展示用，如 {@code backtest}、{@code batch-score}）
     */
    public static void request(String reason) {
        Consumer<String> l = listener;
        if (l == null) return;
        try {
            l.accept(reason == null ? "unknown" : reason);
        } catch (Throwable t) {
            LOG.debug("analytics warmup listener failed ({}): {}", reason, t.toString());
        }
    }
}
