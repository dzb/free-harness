package com.jujin.harness.app.ops;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 维护模式护栏（审计 2026-11-18-R2 A1）。
 *
 * <p>DataPack 导入要在应用运行中替换 {@code market.db}。备份改善的是"事后可回滚"，
 * 不是"过程安全"：连接池仍握着旧文件的句柄、采集/回测/调度仍在写、删 {@code -wal/-shm}
 * 与在线连接并存可能直接产出 malformed 库。
 *
 * <p>本护栏提供<b>排他窗口</b>：
 * <ul>
 *   <li>{@link #enter(String)} — 进入维护：后来的「工作单元」一律被拒（503）；
 *       等待已登记的在途单元归零（有上限，超时宁可失败也不静默并发）。</li>
 *   <li>{@link #exit()} — 退出维护（幂等，异常路径也必须调用）。</li>
 *   <li>{@link #withLease(String, Lease)} — 工作单元包装：维护中直接抛
 *       {@link MaintenanceRejectedException}。</li>
 * </ul>
 *
 * <p>设计取舍：这是一层<b>协作式</b>护栏——只有走了 {@code withLease} 的入口受保护。
 * 因此接入了诊断执行、组合成交、批量诊断、回测 job 四条"会写库/烧钱"的主路径；
 * 采集与调度由 {@code DataPackService} 在维护窗口内直接关闭连接池与停用 scheduler 兜底。
 * 这比号称"全局暂停"但实际漏一半更诚实。
 */
public final class MaintenanceGuard {

    private static final Logger LOG = LoggerFactory.getLogger(MaintenanceGuard.class);

    /** 等待在途单元归零的上限默认值——超时即拒绝导入（宁可不导入，不冒险并发换库）。 */
    private static final long DEFAULT_DRAIN_TIMEOUT_MS = 30_000;

    private static final AtomicBoolean MAINTENANCE = new AtomicBoolean(false);
    private static final AtomicInteger IN_FLIGHT = new AtomicInteger(0);
    private static volatile String reason = "";

    /**
     * 排空超时（ms）——系统属性 {@code maintenance.drain.timeout.ms} 可覆盖（测试用），
     * 缺省 30s。生产不设此属性。
     */
    private static long drainTimeoutMs() {
        String v = System.getProperty("maintenance.drain.timeout.ms");
        if (v == null || v.isBlank()) return DEFAULT_DRAIN_TIMEOUT_MS;
        try { return Math.max(0, Long.parseLong(v.strip())); }
        catch (NumberFormatException e) { return DEFAULT_DRAIN_TIMEOUT_MS; }
    }

    private MaintenanceGuard() {}

    /** 维护中被拒的工作单元。 */
    public static final class MaintenanceRejectedException extends RuntimeException {
        public MaintenanceRejectedException(String message) { super(message); }
    }

    /** 工作单元体。 */
    @FunctionalInterface
    public interface Lease<T> {
        T run() throws Exception;
    }

    public static boolean active() { return MAINTENANCE.get(); }

    public static String reason() { return reason; }

    public static int inFlight() { return IN_FLIGHT.get(); }

    /**
     * 进入维护模式并排空在途单元。
     *
     * @return true = 已进入（后续必须 {@link #exit()}）；false = 已有维护在进行
     * @throws MaintenanceRejectedException 排空超时（有单元长时间不归零）
     */
    public static boolean enter(String why) {
        if (!MAINTENANCE.compareAndSet(false, true)) {
            LOG.warn("维护模式已在运行（{}），忽略重复进入请求: {}", reason, why);
            return false;
        }
        reason = why == null ? "" : why;
        LOG.info("进入维护模式: {}（在途 {}）", reason, IN_FLIGHT.get());
        long drainTimeout = drainTimeoutMs();
        long deadline = System.currentTimeMillis() + drainTimeout;
        while (IN_FLIGHT.get() > 0) {
            if (System.currentTimeMillis() > deadline) {
                MAINTENANCE.set(false);
                throw new MaintenanceRejectedException(
                    "排空超时：仍有 " + IN_FLIGHT.get() + " 个在途工作单元未完成（"
                    + drainTimeout + "ms），已拒绝本次维护操作");
            }
            try { Thread.sleep(100); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                MAINTENANCE.set(false);
                throw new MaintenanceRejectedException("排空被中断，已退出维护模式");
            }
        }
        LOG.info("排空完成，维护窗口开启");
        return true;
    }

    /** 退出维护（幂等）。 */
    public static void exit() {
        if (MAINTENANCE.compareAndSet(true, false)) {
            LOG.info("退出维护模式（原由: {}）", reason);
            reason = "";
        }
    }

    /**
     * 在维护护栏下执行工作单元：维护中直接拒绝，否则登记在途计数。
     *
     * <p>只包"会写库/烧钱/改状态"的主路径；纯读接口不包（维护期间读旧库是可接受的）。
     */
    public static <T> T withLease(String what, Lease<T> body) throws Exception {
        if (MAINTENANCE.get()) {
            throw new MaintenanceRejectedException(
                "系统维护中（" + reason + "），请稍后重试: " + what);
        }
        IN_FLIGHT.incrementAndGet();
        try {
            // 登记后再检查一次：enter() 可能在 increment 之前刚把 MAINTENANCE 置位并看到 0
            if (MAINTENANCE.get()) {
                throw new MaintenanceRejectedException(
                    "系统维护中（" + reason + "），请稍后重试: " + what);
            }
            return body.run();
        } finally {
            IN_FLIGHT.decrementAndGet();
        }
    }
}
