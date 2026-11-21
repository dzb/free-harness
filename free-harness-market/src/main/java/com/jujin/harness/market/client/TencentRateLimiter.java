package com.jujin.harness.market.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 腾讯 K 线全局限流器 — 自适应防封。
 *
 * <p>腾讯 stgw 网关对请求频率敏感（实测持续 ~10 req/s 约 20 分钟触发风控 501；
 * 5 req/s + 批次冷却更稳；8 线程重采时曾因过密请求被整体封禁 302）。
 * 本限流器综合三层防护：
 * <ol>
 *   <li><b>基础间隔 + 随机抖动</b>：全局串行，默认 500ms + 0~100ms 抖动（≤2 req/s 持续），
 *       防同步突发；间隔可经 {@code ratelimit.tencentMinIntervalMs} 配置。</li>
 *   <li><b>封禁逐级退避</b>：检测到风控后按 30s → 120s → 600s 逐级升级冷却，
 *       不硬闯；冷却期内 {@link #isBlocked()} 为 true，调用方可跳过腾讯走备用源。</li>
 *   <li><b>解封缓慢恢复</b>：连续 {@value #RECOVERY_SUCCESSES} 次成功请求才降一级，
 *       防止一恢复就立刻打到上一级频率。</li>
 * </ol>
 *
 * <p><b>锁域纪律</b>（审计修复 2026-09）：冷却等待绝不持锁 — 旧实现在 {@code acquire()}
 * 的监视器内 sleep 最长 10 分钟，把 {@link #isBlocked()} 等状态查询一并锁死，
 * 封禁期调用方的"熔断即跳备用源"逻辑反而整体挂起。现冷却为锁外分片自旋，
 * 间隔配速用独立 pacing 锁 + 槽位预约（睡眠在锁外），状态读写走 status 锁的
 * 微秒级临界区。间隔计量用 {@code nanoTime}（免疫 NTP 回拨）；冷却截止保留
 * epoch millis 仅因需跨重启落盘。
 *
 * <p><b>状态落盘</b>：封禁级别/冷却截止写入 {@code ~/.free-harness/runtime/tencent_rate_limit.json}，
 * 重启后保持熔断，避免解封前立刻再硬闯同一被封 IP。
 */
/** 配速核心与 {@link IntervalRateLimiter} 同款锁域纪律（pacingLock+槽位预约+锁外
 *  sleep）——刻意未继承：叠加退避/冷却/落盘三层状态（轮次 2 审计判定：合并需带
 *  TencentRateLimiterTest 全量回归，两处改动须双改）。 */
public final class TencentRateLimiter {

    private static final Logger LOG = LoggerFactory.getLogger(TencentRateLimiter.class);

    /** 默认基础请求间隔（毫秒）。默认 500ms + 抖动 ≤2 req/s 持续，稳妥。 */
    private static final long DEFAULT_BASE_INTERVAL_MS = 500;
    private static final long DEFAULT_JITTER_MS = 100;

    /** 封禁退避阶梯（毫秒）— 逐级升级。 */
    private static final long[] BLOCK_BACKOFF_MS = {30_000, 120_000, 600_000};

    /** 腾讯风控特征状态码 — 仅这些计入熔断。其余非 200（如参数非法的 4xx）是调用方问题。 */
    private static final int[] RISK_CONTROL_STATUSES = {302, 403, 429, 501};

    /** 解封后连续成功请求数 → 降一级。 */
    static final int RECOVERY_SUCCESSES = 20;

    /** 状态文件名（落在 runtimeDir，重启保持熔断；2026-11-07 前硬编码 user.home 不吃 HARNESS_DATA_DIR）。 */
    private static final String STATE_FILE = "tencent_rate_limit.json";

    /** 冷却自旋分片（毫秒）— 响应 configure/恢复等状态变化。 */
    private static final long COOLDOWN_SLICE_MS = 250;

    private volatile long baseIntervalMs = DEFAULT_BASE_INTERVAL_MS;
    private volatile long jitterMs = DEFAULT_JITTER_MS;

    /** 无锁读路径（isBlocked/acquire 冷却检查）依赖 volatile。 */
    private volatile long blockedUntilMs;
    private volatile int blockLevel;              // 0 = 正常
    /** 冷却散场当天基础间隔翻倍（防"好了伤疤立刻再撞"，2026-09 上游封禁复盘）。仅内存态。 */
    private volatile java.time.LocalDate slowdownUntilDate;

    private final Object statusLock = new Object();
    private int consecutiveSuccess;               // guarded by statusLock

    private final Object pacingLock = new Object();
    private long lastSlotNs;                      // guarded by pacingLock（槽位预约）

    /** 全局单例。 */
    public static final TencentRateLimiter INSTANCE = new TencentRateLimiter();

    private TencentRateLimiter() {
        loadState();
    }

    /** 启动时按配置覆盖限流参数（来自 config.json 的 {@code ratelimit.tencentMinIntervalMs} 等）。 */
    public void configure(long baseIntervalMs, long jitterMs) {
        this.baseIntervalMs = Math.max(50, baseIntervalMs);
        this.jitterMs = Math.max(0, jitterMs);
        LOG.info("TencentRateLimiter configured: {}ms + jitter {}ms", this.baseIntervalMs, this.jitterMs);
    }

    /** 当前基础间隔（ms）— 只在恢复期降速时读取（应用新间隔时保留既有抖动）。 */
    public long baseIntervalMs() { return baseIntervalMs; }

    /** 当前抖动上限（ms）— 用途同上。 */
    public long jitterMs() { return jitterMs; }

    /** 获取发送许可 — 阻塞直到满足基础间隔 + 冷却 + 抖动。等待全程不持状态锁。 */
    public void acquire() throws InterruptedException {
        awaitCooldown();
        long waitNs;
        synchronized (pacingLock) {
            long now = System.nanoTime();
            long intervalNs = currentIntervalMs() * 1_000_000L;
            long slot = Math.max(now, lastSlotNs + intervalNs);
            lastSlotNs = slot;
            waitNs = slot - now;
        }
        if (waitNs > 0) {
            Thread.sleep(waitNs / 1_000_000L, (int) (waitNs % 1_000_000L));
        }
    }

    /** 冷却期锁外分片等待 — 期间 isBlocked()/noteBlock()/configure() 不受影响。 */
    private void awaitCooldown() throws InterruptedException {
        long remaining = blockedUntilMs - System.currentTimeMillis();
        while (remaining > 0) {
            Thread.sleep(Math.min(remaining, COOLDOWN_SLICE_MS));
            remaining = blockedUntilMs - System.currentTimeMillis();
        }
    }

    private long currentIntervalMs() {
        long interval = baseIntervalMs
            + (jitterMs > 0 ? ThreadLocalRandom.current().nextLong(jitterMs + 1) : 0);
        int level = blockLevel;
        if (level > 0) interval *= (level + 1); // 封禁后放大间隔
        var slow = slowdownUntilDate;
        if (slow != null && !slow.isBefore(com.jujin.harness.market.TimeUtils.nowCn())) {
            interval *= 2;                      // 解封当日持续降速
        }
        return interval;
    }

    /**
     * 按上游状态码归因 — 仅风控特征码（302 重定向封禁 / 403 禁止 / 429 限流 /
     * 501 网关风控）升级熔断；其余非 200（含垃圾 code 的 4xx）不惩罚全局，
     * 否则调用方可用畸形参数远程封死主数据源。
     */
    public void noteStatus(int statusCode) {
        if (isRiskControlStatus(statusCode)) noteBlock();
    }

    /** 测试专用: 清零封禁态并落盘(进程运行期不回读文件, 写回安全)。 */
    public void resetForTests() {
        noteBlockReset();
    }

    private synchronized void noteBlockReset() {
        blockLevel = 0;
        consecutiveSuccess = 0;
        blockedUntilMs = 0;
        slowdownUntilDate = null;
        saveState();
    }

    public static boolean isRiskControlStatus(int statusCode) {
        for (int s : RISK_CONTROL_STATUSES) if (s == statusCode) return true;
        return false;
    }

    /** 检测到风控/限流 → 逐级升级封禁冷却（只升不降，多线程安全），并落盘。 */
    public void noteBlock() {
        synchronized (statusLock) {
            blockLevel = Math.min(blockLevel + 1, BLOCK_BACKOFF_MS.length);
            blockedUntilMs = System.currentTimeMillis() + BLOCK_BACKOFF_MS[blockLevel - 1];
            consecutiveSuccess = 0;
            LOG.warn("Tencent rate-limit detected — block level {} → cooling {}s",
                blockLevel, BLOCK_BACKOFF_MS[blockLevel - 1] / 1000);
            saveState();
        }
    }

    /** 一次成功请求 → 解封后缓慢恢复（连续成功 {@value #RECOVERY_SUCCESSES} 次降一级）。 */
    public void noteSuccess() {
        synchronized (statusLock) {
            if (blockLevel > 0) {
                consecutiveSuccess++;
                if (consecutiveSuccess >= RECOVERY_SUCCESSES) {
                    blockLevel--;
                    consecutiveSuccess = 0;
                    if (blockLevel == 0) {
                        blockedUntilMs = 0; // 完全恢复 → 清除冷却截止
                        slowdownUntilDate = com.jujin.harness.market.TimeUtils.nowCn();
                        LOG.info("Tencent rate limiter recovered to normal (2x interval today)");
                    }
                    saveState();
                }
            }
        }
    }

    /** 熔断是否开启 — 调用方据此跳过腾讯直接走备用源。无锁（volatile 读），冷却睡眠期间亦可即时应答。 */
    public boolean isBlocked() {
        return blockedUntilMs > System.currentTimeMillis();
    }

    /** 当前封禁级别（0 = 正常）。无锁。 */
    public int blockLevel() { return blockLevel; }

    /**
     * 剩余冷却毫秒（0 = 未封禁）。无锁 volatile 读——调用方按真实冷却剩余时间等待，
     * 而不是拍脑袋退避。首启基准指数重试用它（上限 150s）。
     */
    public long remainingCooldownMs() {
        return Math.max(0, blockedUntilMs - System.currentTimeMillis());
    }

    // ── 状态落盘（重启保持熔断）────────────────────────────
    // saveState/loadState 均在 statusLock 语义下调用或初始化期单线程调用。

    private void loadState() {
        try {
            Path f = stateFile();
            if (!Files.exists(f)) return;
            String json = Files.readString(f);
            var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(json);
            if (obj == null) return;
            Long until = obj.getLong("blockedUntilMs");
            Integer level = obj.getInt("blockLevel");
            if (until != null && level != null
                    && until > System.currentTimeMillis() && level > 0) {
                blockedUntilMs = until;
                blockLevel = level;
                LOG.warn("TencentRateLimiter restored block state: level {}, cooling until {}",
                    level, java.time.Instant.ofEpochMilli(until));
            }
        } catch (Exception ignored) {
            // 状态文件损坏/不可读 — 忽略，走默认
        }
    }

    private void saveState() {
        try {
            Files.createDirectories(stateFile().getParent());
            String json = "{\"blockLevel\":" + blockLevel
                + ",\"blockedUntilMs\":" + blockedUntilMs + "}\n";
            Files.writeString(stateFile(), json,
                StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            LOG.debug("TencentRateLimiter saveState failed: {}", e.getMessage());
        }
    }

    private static Path stateFile() {
        return com.jujin.harness.kernel.DataLayout.runtimeDir().resolve(STATE_FILE);
    }
}
