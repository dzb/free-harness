package com.jujin.harness.market;

import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.harness.market.collect.CollectSettings;
import com.jujin.harness.market.client.TencentRateLimiter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;

/**
 * 启动时把 {@code collect.kline.earliest} / 深补节奏 / 东财封禁窗口灌进 {@link CollectSettings}
 * （静态口径，采集链路在静态上下文里读它；与 {@link RateLimitApplier} 同一套路）。
 * 另应用恢复期降速键 {@code collect.tencent.minIntervalMs}（显式配置才覆盖限流器）。
 *
 * <p>配置非法（格式错）→ 保留默认值并告警，不因一个可选项挡住启动。
 */
public final class CollectSettingsApplier implements RuntimeHook {

    private static final Logger LOG = LoggerFactory.getLogger(CollectSettingsApplier.class);

    private final String earliest;
    private final String tencentDisabled;
    private final String backfillIntervalMs;
    private final String backfillChunkSize;
    private final String backfillChunkRestMs;
    private final String backfillNightOnly;
    private final String backfillTencentRetryAfterMs;
    private final String backfillSource;
    private final String eastmoneyBanWindowMs;
    private final String tencentMinIntervalMs;

    @Inject
    public CollectSettingsApplier(
            @Symbol("${collect.kline.earliest:" + CollectSettings.DEFAULT_KLINE_EARLIEST_TEXT + "}") String earliest,
            @Symbol("${collect.tencent.disabled:" + CollectSettings.DEFAULT_TENCENT_DISABLED + "}") String tencentDisabled,
            @Symbol("${collect.backfill.intervalMs:" + CollectSettings.DEFAULT_BACKFILL_INTERVAL_MS + "}") String backfillIntervalMs,
            @Symbol("${collect.backfill.chunkSize:" + CollectSettings.DEFAULT_BACKFILL_CHUNK_SIZE + "}") String backfillChunkSize,
            @Symbol("${collect.backfill.chunkRestMs:" + CollectSettings.DEFAULT_BACKFILL_CHUNK_REST_MS + "}") String backfillChunkRestMs,
            @Symbol("${collect.backfill.nightOnly:" + CollectSettings.DEFAULT_BACKFILL_NIGHT_ONLY + "}") String backfillNightOnly,
            @Symbol("${collect.backfill.tencentRetryAfterMs:" + CollectSettings.DEFAULT_TENCENT_RETRY_AFTER_MS + "}") String backfillTencentRetryAfterMs,
            @Symbol("${collect.backfill.source:}") String backfillSource,
            @Symbol("${collect.eastmoney.banWindowMs:" + CollectSettings.DEFAULT_EASTMONEY_BAN_WINDOW_MS + "}") String eastmoneyBanWindowMs,
            @Symbol("${collect.tencent.minIntervalMs:}") String tencentMinIntervalMs) {
        this.earliest = earliest;
        this.tencentDisabled = tencentDisabled;
        this.backfillIntervalMs = backfillIntervalMs;
        this.backfillChunkSize = backfillChunkSize;
        this.backfillChunkRestMs = backfillChunkRestMs;
        this.backfillNightOnly = backfillNightOnly;
        this.backfillTencentRetryAfterMs = backfillTencentRetryAfterMs;
        this.backfillSource = backfillSource;
        this.eastmoneyBanWindowMs = eastmoneyBanWindowMs;
        this.tencentMinIntervalMs = tencentMinIntervalMs;
    }

    @Override
    public void start(Container container) {
        LocalDate parsed = null;
        try {
            parsed = LocalDate.parse(earliest.trim());
        } catch (DateTimeParseException | NullPointerException e) {
            LOG.warn("非法 {}={} → 沿用默认地板 {}",
                CollectSettings.KLINE_EARLIEST_KEY, earliest, CollectSettings.DEFAULT_KLINE_EARLIEST);
        }
        CollectSettings.setKlineEarliest(parsed);
        boolean disabled = "true".equalsIgnoreCase(
            tencentDisabled != null ? tencentDisabled.strip()
                : String.valueOf(CollectSettings.DEFAULT_TENCENT_DISABLED));
        CollectSettings.setTencentDisabled(disabled);
        CollectSettings.setBackfillIntervalMs(CollectSettings.parseLong(backfillIntervalMs,
            CollectSettings.DEFAULT_BACKFILL_INTERVAL_MS,
            CollectSettings.MIN_BACKFILL_INTERVAL_MS,
            CollectSettings.MAX_BACKFILL_INTERVAL_MS));
        CollectSettings.setBackfillChunkSize((int) CollectSettings.parseLong(backfillChunkSize,
            CollectSettings.DEFAULT_BACKFILL_CHUNK_SIZE, 1, 10_000));
        CollectSettings.setBackfillChunkRestMs(CollectSettings.parseLong(backfillChunkRestMs,
            CollectSettings.DEFAULT_BACKFILL_CHUNK_REST_MS, 0, 3_600_000L));
        CollectSettings.setBackfillNightOnly(CollectSettings.parseBool(backfillNightOnly, CollectSettings.DEFAULT_BACKFILL_NIGHT_ONLY));
        CollectSettings.setBackfillSource(backfillSource);
        CollectSettings.setBackfillTencentRetryAfterMs(CollectSettings.parseLong(backfillTencentRetryAfterMs,
            CollectSettings.DEFAULT_TENCENT_RETRY_AFTER_MS,
            CollectSettings.MIN_TENCENT_RETRY_AFTER_MS,
            CollectSettings.MAX_TENCENT_RETRY_AFTER_MS));
        CollectSettings.setEastmoneyBanWindowMs(CollectSettings.parseLong(eastmoneyBanWindowMs,
            CollectSettings.DEFAULT_EASTMONEY_BAN_WINDOW_MS,
            CollectSettings.MIN_EASTMONEY_BAN_WINDOW_MS,
            CollectSettings.MAX_EASTMONEY_BAN_WINDOW_MS));
        CollectSettings.setTencentMinIntervalMs(CollectSettings.parseLong(tencentMinIntervalMs,
            CollectSettings.DEFAULT_TENCENT_MIN_INTERVAL_MS,
            CollectSettings.MIN_TENCENT_MIN_INTERVAL_MS,
            CollectSettings.MAX_TENCENT_MIN_INTERVAL_MS));
        // 腾讯全局限速（恢复期降速）：**只有显式配置才覆盖限流器** —— 未配置时沿用
        // RateLimitApplier 依 ratelimit.tencentMinIntervalMs 应用的结果，不静默改写既有键。
        // 本钩子在 DataModule 中注册于 RateLimitApplier 之后（同一 anchor，按注册顺序稳定排序），
        // 故显式值一定最后生效；抖动沿用限流器当前值，不被重置。
        boolean tencentRateExplicit =
            tencentMinIntervalMs != null && !tencentMinIntervalMs.isBlank();
        if (tencentRateExplicit) {
            TencentRateLimiter.INSTANCE.configure(CollectSettings.tencentMinIntervalMs(),
                TencentRateLimiter.INSTANCE.jitterMs());
            LOG.info("腾讯节奏 applied: interval={}ms（{}={}）",
                CollectSettings.tencentMinIntervalMs(), CollectSettings.TENCENT_MIN_INTERVAL_KEY,
                tencentMinIntervalMs.strip());
        }
        LOG.info("日线历史地板 applied: {}；腾讯源{}；深补节奏 interval={}ms chunk={} rest={}ms nightOnly={} tencentRetryAfter={}ms eastmoneyBan={}ms；腾讯限速 {}",
            CollectSettings.klineEarliest(),
            disabled ? "已禁用（collect.tencent.disabled=true）" : "启用",
            CollectSettings.backfillIntervalMs(), CollectSettings.backfillChunkSize(),
            CollectSettings.backfillChunkRestMs(), CollectSettings.backfillNightOnly(),
            CollectSettings.backfillTencentRetryAfterMs(), CollectSettings.eastmoneyBanWindowMs(),
            tencentRateExplicit
                ? CollectSettings.tencentMinIntervalMs() + "ms（" + CollectSettings.TENCENT_MIN_INTERVAL_KEY + "）"
                : "未覆盖（沿用 ratelimit.*）");
    }
}
