package com.jujin.harness.kernel;

import java.time.LocalDate;

/**
 * 采集窗口与数据地板的共享口径（第 0 层：market / app 共用，避免三处各写一套年数）。
 *
 * <p><b>默认窗口</b>：{@code collect.historyYears}（默认 3，钳 1–10），起点是
 * <b>年初对齐</b>——{@code LocalDate.of(今年 - N, 1, 1)}，从 1 月算，不用「今天减 N 年」：
 * 后者会让同一年内不同日启动得到不同的起点，断点续跑/覆盖判定随之抖动。
 *
 * <p><b>地板</b>：{@code collect.kline.earliest}（默认 2015-01-01）。早于地板不静默钳制，
 * 调用方必须明确拒绝（HTTP 400 / 工具返回错误）——静默改道会让用户以为补到了，其实没有。
 *
 * <p>与 {@code TencentRateLimiter} 一样是静态口径：配置由 IoC 钩子在启动时灌一次
 * （{@code CollectSettingsApplier}），调用方在静态上下文里也能读到。
 */
public final class CollectSettings {

    /** 默认采集窗口年数（年初对齐）。 */
    public static final String HISTORY_YEARS_KEY = "collect.historyYears";
    public static final int DEFAULT_HISTORY_YEARS = 3;
    public static final int MIN_HISTORY_YEARS = 1;
    public static final int MAX_HISTORY_YEARS = 10;

    /** 日线历史地板（早于此的请求明确拒绝）。 */
    public static final String KLINE_EARLIEST_KEY = "collect.kline.earliest";
    public static final LocalDate DEFAULT_KLINE_EARLIEST = LocalDate.of(2015, 1, 1);

    /** 运维开关：跳过腾讯（长期不可用时强制降级；也用于验证"非首选源"降级）。 */
    public static final String TENCENT_DISABLED_KEY = "collect.tencent.disabled";

    // ── 深补节奏（2026-11-20：腾讯对持续 ~2 req/s 触发滥用保护，全市场深补必须降速/分片） ──
    /** 深补每请求间隔（窗口循环 + 探针共用），默认 2000ms，钳 500–10000。 */
    public static final String BACKFILL_INTERVAL_KEY = "collect.backfill.intervalMs";
    public static final long DEFAULT_BACKFILL_INTERVAL_MS = 2_000L;
    public static final long MIN_BACKFILL_INTERVAL_MS = 500L;
    public static final long MAX_BACKFILL_INTERVAL_MS = 10_000L;

    /** 每片代码数（片间休息），默认 1000。 */
    public static final String BACKFILL_CHUNK_SIZE_KEY = "collect.backfill.chunkSize";
    public static final int DEFAULT_BACKFILL_CHUNK_SIZE = 1_000;

    /** 片间休息，默认 300000ms（5 分钟）。 */
    public static final String BACKFILL_CHUNK_REST_KEY = "collect.backfill.chunkRestMs";
    public static final long DEFAULT_BACKFILL_CHUNK_REST_MS = 300_000L;

    /** 仅夜间（22:00–07:00 CN）推进；白天置 pausedUntil 到下一个 22:00。默认 false。 */
    public static final String BACKFILL_NIGHT_ONLY_KEY = "collect.backfill.nightOnly";

    /** 运维强制深补源（tencent|eastmoney|tickflow；空 = 按优先级自动选）。 */
    public static final String BACKFILL_SOURCE_KEY = "collect.backfill.source";

    // ── 腾讯全局限速（恢复期降速补齐）──────────────────────────
    /**
     * 腾讯请求**基础间隔**（ms），默认 {@value #DEFAULT_TENCENT_MIN_INTERVAL_MS}，
     * 钳 {@value #MIN_TENCENT_MIN_INTERVAL_MS}–{@value #MAX_TENCENT_MIN_INTERVAL_MS}。
     *
     * <p>2026-11-21 本机实测：三入口轮换下约 2280 次请求仍把仅存的可用入口打到 501——
     * 本 IP 的可持续速率低于 2 req/s。恢复期可用 {@code -Dcollect.tencent.minIntervalMs=1000}
     * 以 1 req/s 慢速补齐，不再把唯一可用入口打死。
     *
     * <p><b>显式配置时才覆盖</b>：未配置则沿用 {@code ratelimit.tencentMinIntervalMs}
     * （由 {@code RateLimitApplier} 应用）——不静默改写既有键。
     */
    public static final String TENCENT_MIN_INTERVAL_KEY = "collect.tencent.minIntervalMs";
    public static final long DEFAULT_TENCENT_MIN_INTERVAL_MS = 500L;
    public static final long MIN_TENCENT_MIN_INTERVAL_MS = 200L;
    public static final long MAX_TENCENT_MIN_INTERVAL_MS = 5_000L;

    /**
     * 东财 K 线封禁恢复窗口（默认 6 小时，钳 1 分钟–24 小时）。
     *
     * <p><b>封禁粒度（2026-11-21 本机 curl 实测，勿再扩大描述）</b>：东财的阻断是
     * **单接口签名级**（host + path + 查询参数）——同一 host、同一路径，换参数就可能一封一通：
     * <ul>
     *   <li><b>已实测被封</b>：{@code push2his .../api/qt/stock/kline/get}（日线；换 secid、
     *       换 lmt/beg-end 参数形态均复现）；{@code push2[delay] .../api/qt/clist/get?fs=m:90+t:2}
     *       （行业板块列表；同路径换成 {@code fs=m:90+t:3} 概念板块则 200）</li>
     *   <li><b>已实测正常</b>：{@code push2his .../trends2/get}、{@code push2his .../fflow/daykline/get}、
     *       {@code push2 .../fflow/daykline/get}、{@code push2delay .../fflow/daykline/get}、
     *       {@code clist/get?fs=m:90+t:3}、datacenter-web、searchapi</li>
     * </ul>
     * 所以它**不是 IP 级、不是 host 级、不是子域级、不是「push2 家族」级**封禁；
     * 任何"整域熔断"都会误伤。参考项目曾记录更重的 IP 级封禁（20+ 小时），那是另一种封禁态
     * （历史记录，非本机当前状态）；本长窗口同时覆盖两者。
     *
     * <p>窗口按 {@code (source, op)} 分槽，只作用在被记录为失败的那个 op。生产门禁目前只挂在
     * {@code eastmoney|kline_day}（{@code EastmoneyKLineClient.fetchDay} +
     * {@code DataBackfillService.eastmoneyUsable}）。**不要**据此给 push2/push2delay/
     * datacenter/searchapi 加共享熔断——实测同 host 其它接口是健康的，共享熔断会把它们一起判死。
     * 其它源（腾讯/新浪/TickFlow）仍 5 分钟。窗口到期后如仍失败再指数顺延（6h → 12h → 24h，
     * 见 {@code SourceHealth}）。
     */
    public static final String EASTMONEY_BAN_WINDOW_KEY = "collect.eastmoney.banWindowMs";
    public static final long DEFAULT_EASTMONEY_BAN_WINDOW_MS = 6 * 3_600_000L;
    public static final long MIN_EASTMONEY_BAN_WINDOW_MS = 60_000L;
    public static final long MAX_EASTMONEY_BAN_WINDOW_MS = 24 * 3_600_000L;

    /** 腾讯连续限流后"粘性降级"到东财的时长（默认 30 分钟，钳 60s–2h；失败顺延加倍）。 */
    public static final String BACKFILL_TENCENT_RETRY_AFTER_KEY = "collect.backfill.tencentRetryAfterMs";
    public static final long DEFAULT_TENCENT_RETRY_AFTER_MS = 1_800_000L;
    public static final long MIN_TENCENT_RETRY_AFTER_MS = 60_000L;
    public static final long MAX_TENCENT_RETRY_AFTER_MS = 7_200_000L;

    private static volatile LocalDate klineEarliest = DEFAULT_KLINE_EARLIEST;
    private static volatile boolean tencentDisabled;
    private static volatile long backfillIntervalMs = DEFAULT_BACKFILL_INTERVAL_MS;
    private static volatile int backfillChunkSize = DEFAULT_BACKFILL_CHUNK_SIZE;
    private static volatile long backfillChunkRestMs = DEFAULT_BACKFILL_CHUNK_REST_MS;
    private static volatile boolean backfillNightOnly;
    private static volatile long backfillTencentRetryAfterMs = DEFAULT_TENCENT_RETRY_AFTER_MS;
    private static volatile String backfillSource;
    private static volatile long tencentMinIntervalMs = DEFAULT_TENCENT_MIN_INTERVAL_MS;
    private static volatile long eastmoneyBanWindowMs = DEFAULT_EASTMONEY_BAN_WINDOW_MS;

    private CollectSettings() {}

    /**
     * 年初对齐的窗口起点：{@code today} 所在年的前 {@code years} 年的 1 月 1 日。
     * 纯函数（跨年边界可测）。
     */
    public static LocalDate yearAlignedSince(LocalDate today, int years) {
        return LocalDate.of(today.getYear() - clampYears(years), 1, 1);
    }

    /** 钳到 [{@value #MIN_HISTORY_YEARS}, {@value #MAX_HISTORY_YEARS}]。 */
    public static int clampYears(int years) {
        return Math.max(MIN_HISTORY_YEARS, Math.min(MAX_HISTORY_YEARS, years));
    }

    /** 解析配置的年数（空/非法 → 默认；越界钳制）。纯函数（可测）。 */
    public static int parseYears(String raw) {
        if (raw == null || raw.isBlank()) return DEFAULT_HISTORY_YEARS;
        try {
            return clampYears(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return DEFAULT_HISTORY_YEARS;
        }
    }

    /** 腾讯是否被运维禁用（默认 false）。 */
    public static boolean tencentDisabled() {
        return tencentDisabled;
    }

    public static void setTencentDisabled(boolean value) {
        tencentDisabled = value;
    }

    public static LocalDate klineEarliest() {
        return klineEarliest;
    }

    /** 启动钩子灌入配置；null 回落默认地板。 */
    public static void setKlineEarliest(LocalDate date) {
        klineEarliest = date != null ? date : DEFAULT_KLINE_EARLIEST;
    }

    // ── 深补节奏读写 ─────────────────────────────────────────

    public static long backfillIntervalMs() { return backfillIntervalMs; }

    public static void setBackfillIntervalMs(long v) {
        backfillIntervalMs = clamp(v, MIN_BACKFILL_INTERVAL_MS, MAX_BACKFILL_INTERVAL_MS);
    }

    public static int backfillChunkSize() { return backfillChunkSize; }

    public static void setBackfillChunkSize(int v) {
        backfillChunkSize = (int) clamp(v, 1, 10_000);
    }

    public static long backfillChunkRestMs() { return backfillChunkRestMs; }

    public static void setBackfillChunkRestMs(long v) {
        backfillChunkRestMs = clamp(v, 0, 3_600_000L);
    }

    public static boolean backfillNightOnly() { return backfillNightOnly; }

    public static void setBackfillNightOnly(boolean v) { backfillNightOnly = v; }

    public static long backfillTencentRetryAfterMs() { return backfillTencentRetryAfterMs; }

    /** 强制深补源（空 = 自动）。 */
    public static String backfillSource() { return backfillSource; }

    public static void setBackfillSource(String source) {
        backfillSource = source == null || source.isBlank() ? null : source.trim().toLowerCase();
    }

    public static void setBackfillTencentRetryAfterMs(long v) {
        backfillTencentRetryAfterMs = clamp(v, MIN_TENCENT_RETRY_AFTER_MS, MAX_TENCENT_RETRY_AFTER_MS);
    }

    /** 腾讯请求基础间隔（ms）— 只在 {@code collect.tencent.minIntervalMs} 显式配置时覆盖限流器。 */
    public static long tencentMinIntervalMs() { return tencentMinIntervalMs; }

    public static void setTencentMinIntervalMs(long v) {
        tencentMinIntervalMs = clamp(v, MIN_TENCENT_MIN_INTERVAL_MS, MAX_TENCENT_MIN_INTERVAL_MS);
    }

    /** 东财 push2 系列封禁恢复窗口（ms）。 */
    public static long eastmoneyBanWindowMs() { return eastmoneyBanWindowMs; }

    public static void setEastmoneyBanWindowMs(long v) {
        eastmoneyBanWindowMs = clamp(v, MIN_EASTMONEY_BAN_WINDOW_MS, MAX_EASTMONEY_BAN_WINDOW_MS);
    }

    /** 解析长整型配置（空/非法 → 默认；越界钳制）。纯函数（可测）。 */
    public static long parseLong(String raw, long def, long min, long max) {
        if (raw == null || raw.isBlank()) return clamp(def, min, max);
        try {
            return clamp(Long.parseLong(raw.trim()), min, max);
        } catch (NumberFormatException e) {
            return clamp(def, min, max);
        }
    }

    /** 解析布尔配置（"true"/"1"/"yes"/"on" 为真；空/其它 → 默认）。纯函数。 */
    public static boolean parseBool(String raw, boolean def) {
        if (raw == null || raw.isBlank()) return def;
        String v = raw.trim().toLowerCase(java.util.Locale.ROOT);
        if (java.util.Set.of("true", "1", "yes", "on").contains(v)) return true;
        if (java.util.Set.of("false", "0", "no", "off").contains(v)) return false;
        return def;
    }

    private static long clamp(long v, long min, long max) {
        return Math.max(min, Math.min(max, v));
    }

    /** 清回默认（测试/运维）。 */
    public static void resetBackfillTuningForTests() {
        backfillIntervalMs = DEFAULT_BACKFILL_INTERVAL_MS;
        backfillChunkSize = DEFAULT_BACKFILL_CHUNK_SIZE;
        backfillChunkRestMs = DEFAULT_BACKFILL_CHUNK_REST_MS;
        backfillNightOnly = false;
        backfillTencentRetryAfterMs = DEFAULT_TENCENT_RETRY_AFTER_MS;
        backfillSource = null;
        eastmoneyBanWindowMs = DEFAULT_EASTMONEY_BAN_WINDOW_MS;
    }

    /** 清回默认腾讯请求间隔（测试/运维）。 */
    public static void resetTencentRateForTests() {
        tencentMinIntervalMs = DEFAULT_TENCENT_MIN_INTERVAL_MS;
    }

    /** 请求起点早于地板 → 调用方必须明确拒绝（不静默钳制）。 */
    public static boolean beforeFloor(LocalDate since) {
        return since != null && since.isBefore(klineEarliest());
    }

    /** 拒绝文案（含地板值，直接回给 HTTP 400 / agent 工具）。 */
    public static String floorMessage(LocalDate since) {
        return "请求起点 " + since + " 早于当前数据地板 " + klineEarliest()
            + "（配置项 " + KLINE_EARLIEST_KEY + "），请改用不早于地板的日期";
    }
}
