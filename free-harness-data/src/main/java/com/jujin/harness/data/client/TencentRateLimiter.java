package com.jujin.harness.data.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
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
 * <p><b>状态落盘</b>：封禁级别/冷却截止写入 {@code ~/.free-harness/runtime/tencent_rate_limit.json}，
 * 重启后保持熔断，避免解封前立刻再硬闯同一被封 IP。
 */
public final class TencentRateLimiter {

    private static final Logger LOG = LoggerFactory.getLogger(TencentRateLimiter.class);

    /** 默认基础请求间隔（毫秒）。默认 500ms + 抖动 ≤2 req/s 持续，稳妥。 */
    private static final long DEFAULT_BASE_INTERVAL_MS = 500;
    private static final long DEFAULT_JITTER_MS = 100;

    /** 封禁退避阶梯（毫秒）— 逐级升级。 */
    private static final long[] BLOCK_BACKOFF_MS = {30_000, 120_000, 600_000};

    /** 解封后连续成功请求数 → 降一级。 */
    static final int RECOVERY_SUCCESSES = 20;

    /** 状态文件（相对 user.home），重启保持熔断。 */
    private static final String STATE_FILE =
        ".free-harness/runtime/tencent_rate_limit.json";

    private volatile long baseIntervalMs = DEFAULT_BASE_INTERVAL_MS;
    private volatile long jitterMs = DEFAULT_JITTER_MS;

    private long lastRequestAt;
    private long blockedUntilMs;
    private int blockLevel;             // 0 = 正常
    private int consecutiveSuccess;

    /** 全局单例。 */
    public static final TencentRateLimiter INSTANCE = new TencentRateLimiter();

    private TencentRateLimiter() {
        loadState();
    }

    /** 启动时按配置覆盖限流参数（来自 config.json 的 {@code ratelimit.tencentMinIntervalMs} 等）。 */
    public synchronized void configure(long baseIntervalMs, long jitterMs) {
        this.baseIntervalMs = Math.max(50, baseIntervalMs);
        this.jitterMs = Math.max(0, jitterMs);
        LOG.info("TencentRateLimiter configured: {}ms + jitter {}ms", this.baseIntervalMs, this.jitterMs);
    }

    /** 获取发送许可 — 阻塞直到满足基础间隔 + 冷却 + 抖动。 */
    public synchronized void acquire() throws InterruptedException {
        long now = System.currentTimeMillis();
        if (blockedUntilMs > now) {
            Thread.sleep(blockedUntilMs - now);
            now = System.currentTimeMillis();
        }
        long interval = baseIntervalMs + (long) (Math.random() * jitterMs);
        if (blockLevel > 0) interval *= (blockLevel + 1); // 封禁后放大间隔
        long target = lastRequestAt + interval;
        if (target > now) Thread.sleep(target - now);
        lastRequestAt = System.currentTimeMillis();
    }

    /** 检测到风控/限流 → 逐级升级封禁冷却（只升不降，多线程安全），并落盘。 */
    public synchronized void noteBlock() {
        blockLevel = Math.min(blockLevel + 1, BLOCK_BACKOFF_MS.length);
        blockedUntilMs = System.currentTimeMillis() + BLOCK_BACKOFF_MS[blockLevel - 1];
        consecutiveSuccess = 0;
        LOG.warn("Tencent rate-limit detected — block level {} → cooling {}s",
            blockLevel, BLOCK_BACKOFF_MS[blockLevel - 1] / 1000);
        saveState();
    }

    /** 一次成功请求 → 解封后缓慢恢复（连续成功 {@value #RECOVERY_SUCCESSES} 次降一级）。 */
    public synchronized void noteSuccess() {
        if (blockLevel > 0) {
            consecutiveSuccess++;
            if (consecutiveSuccess >= RECOVERY_SUCCESSES) {
                blockLevel--;
                consecutiveSuccess = 0;
                if (blockLevel == 0) {
                    blockedUntilMs = 0; // 完全恢复 → 清除冷却截止
                    LOG.info("Tencent rate limiter recovered to normal");
                }
                saveState();
            }
        }
    }

    /** 熔断是否开启 — 调用方据此跳过腾讯直接走备用源。 */
    public synchronized boolean isBlocked() {
        return blockedUntilMs > System.currentTimeMillis();
    }

    public synchronized int blockLevel() { return blockLevel; }

    // ── 状态落盘（重启保持熔断）────────────────────────────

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
        return Path.of(System.getProperty("user.home"), STATE_FILE);
    }
}
