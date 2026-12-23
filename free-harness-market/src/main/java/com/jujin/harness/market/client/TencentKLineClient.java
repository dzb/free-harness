package com.jujin.harness.market.client;

import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.http.HttpClientFacade;
import com.jujin.harness.market.KLineBar;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 腾讯行情 K 线客户端 — 前复权（qfq）全量历史拉取。
 *
 * <p>接口：{@code web.ifzq.gtimg.cn/appstock/app/newfqkline/get}（2026-12-23 从旧
 * {@code fqkline/get} 切到新路径：新路径三入口可用、字段结构相同；旧接口曾间歇
 * 501 且有「缓存历史 + 当天实时价」拼接的问题）。统一响应仍为 qfqday/day，
 * 支持日期区间分段（每段最多 ~640 根）。qfq 为前复权口径（以最新价为准绳，
 * 历史价随除权滚动调整）；腾讯服务端对前复权为负的历史 K 线（长期高分红股
 * 早期被摊薄为负价）直接不返回，因此有效历史深度即正价区间。
 *
 * <p>注意：本客户端当前未消费腾讯返回的成交额字段（{@link TencentBar#amount()}
 * 恒为 ZERO）——消费方如需 amount 需从其他源（如本地存量数据）合并。
 */
public final class TencentKLineClient {

    private static final Logger LOG = LoggerFactory.getLogger(TencentKLineClient.class);

    /**
     * 三个同后端入口（参考 a-stock-data §1.2 实测）：限流各自独立，单入口约 600 次后
     * 返回空 JSON / 被 WAF 拦（本例 2026-11-21 实测 {@code web.ifzq.gtimg.cn} 返回
     * HTTP 501 风控页、另两个入口正常），冷却 120s 后换下一个；三者都不可用才抛错。
     *
     * <p>健康台账仍记 source={@code tencent}（不按 host 拆分），日志标注实际命中 host。
     * **入口级失败不升全局熔断**：501 是入口 WAF，不是 IP 封禁；用 {@link TencentRateLimiter}
     * 全局冷却会把另外两个可用入口一起判死。
     */
    public static final List<String> HOSTS = List.of(
        "https://web.ifzq.gtimg.cn",
        "https://proxy.finance.qq.com/ifzqgtimg",
        "https://ifzq.gtimg.cn");
    private static final String FQKLINE_PATH = "/appstock/app/newfqkline/get";

    /** 单入口失败后的冷却时长（参考项目实测：120s 后换回）。 */
    static final long DEFAULT_HOST_COOLDOWN_MS = 120_000L;
    private static volatile long hostCooldownMs = DEFAULT_HOST_COOLDOWN_MS;
    private static final java.util.Map<String, Long> HOST_DOWN_UNTIL =
        new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile java.util.function.LongSupplier clock = System::currentTimeMillis;

    /** 单入口响应（测试接缝）。 */
    record HostResponse(int status, String body) {}

    /** 单入口 HTTP 调用口（测试接缝：默认走 HttpClientFacade）。 */
    @FunctionalInterface
    interface HostCall {
        HostResponse call(String url) throws IOException, InterruptedException;
    }

    private volatile HostCall hostCall = this::sendRequest;

    /**
     * 分页未完整覆盖请求区间 — 调用方不得把返回值当"整段历史"写入/替换。
     * 典型触发：翻页途中全局熔断（fetchPage 返回空）、服务端无进展、MAX_PAGES 耗尽。
     */
    public static final class PartialFetchException extends RuntimeException {
        public PartialFetchException(String message) { super(message); }
    }

    /** 测试接缝：替换入口 HTTP 调用（不触网）。 */
    void setHostCallForTests(HostCall c) { this.hostCall = c != null ? c : this::sendRequest; }

    static void setClockForTests(java.util.function.LongSupplier c) {
        clock = c != null ? c : System::currentTimeMillis;
    }

    /** 测试/运维：清空入口冷却并恢复默认。 */
    static void resetHostsForTests() {
        HOST_DOWN_UNTIL.clear();
        hostCooldownMs = DEFAULT_HOST_COOLDOWN_MS;
        clock = System::currentTimeMillis;
    }

    /** 观察：当前处于冷却的入口 → 解冻时间点（epoch ms）。 */
    public static java.util.Map<String, Long> hostsDownSnapshot() {
        return java.util.Map.copyOf(HOST_DOWN_UNTIL);
    }

    // ── 同包入口台账共享（分钟线客户端打同一组网关，风控合并计算） ──

    static Long hostDownUntil(String host) { return HOST_DOWN_UNTIL.get(host); }

    static void noteHostDown(String host, String why) { markHostDown(host, why); }

    static void clearHostDown(String host) { HOST_DOWN_UNTIL.remove(host); }

    static long clockNowMs() { return clock.getAsLong(); }

    /**
     * 单段最多 K 线根数（腾讯服务端上限，实测 640）。
     *
     * <p>public：倒序深补的窗口切分以它为单窗容量（{@code BackfillWindow.split}），
     * 窗口大小跟着源端上限走，改这一个常量两边同时生效。
     */
    public static final int PAGE_SIZE = 640;

    /** 分段安全上限，防接口异常导致死循环。 */
    private static final int MAX_PAGES = 12;

    private final com.jujin.harness.market.http.HttpClientFacade http;

    public TencentKLineClient() {
        this(com.jujin.harness.market.http.HttpClientFacade.defaultInstance());
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public TencentKLineClient(com.jujin.harness.market.http.HttpClientFacade http) {
        this.http = http;
    }

    /** 腾讯前复权日线 — date/open/high/low/close/volume（无 amount）。 */
    public record TencentBar(LocalDate date, BigDecimal open, BigDecimal high,
                             BigDecimal low, BigDecimal close, long volume) implements KLineBar {}

    /**
     * 拉取前复权日线（qfq），从 {@code from}（含）到 {@code to}（含）。
     * 分段翻页：第一段取最近 {@value #PAGE_SIZE} 根，随后按区间向前翻，
     * 直到覆盖 {@code from} 或取完。返回升序。
     *
     * @return 升序 K 线；接口异常/无数据返回空列表（不抛）
     */
    public List<KLineBar> fetchQfq(String code, LocalDate from, LocalDate to) {
        return timed("kline_qfq", () -> fetchPaged(code, from, to, true));
    }

    /**
     * 拉取原始日线（raw，不复权）— V2 raw+复权因子方案的数据源
     * （见 {@code docs/data-layer-v2.md} §4）。同 fqkline 接口，
     * param 不带 {@code qfq} 后缀，响应键为 {@code day}。
     */
    public List<KLineBar> fetchDay(String code, LocalDate from, LocalDate to) {
        return timed("kline_day", () -> fetchPaged(code, from, to, false));
    }

    /** 统一计时 + 健康台账记录（失败与被限流都要记）。 */
    private static <T> T timed(String op, java.util.concurrent.Callable<T> call) {
        long start = System.nanoTime();
        try {
            T out = call.call();
            com.jujin.harness.market.health.SourceHealth.record("tencent", op, true,
                (System.nanoTime() - start) / 1_000_000L, null);
            return out;
        } catch (Exception e) {
            long cd = com.jujin.harness.market.health.SourceHealth.cooldownMsOf("tencent");
            String note = (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName())
                + (cd > 0 ? "（冷却剩余 " + cd / 1000 + "s）" : "");
            com.jujin.harness.market.health.SourceHealth.record("tencent", op, false,
                (System.nanoTime() - start) / 1_000_000L, note);
            if (e instanceof RuntimeException re) throw re;
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private List<KLineBar> fetchPaged(String code, LocalDate from, LocalDate to, boolean qfq) {
        if (com.jujin.harness.market.collect.CollectSettings.tencentDisabled()) return List.of();
        var result = new ArrayList<KLineBar>();
        LocalDate cursorEnd = to;
        LocalDate prevFirst = null;
        boolean complete = false;
        for (int page = 0; page < MAX_PAGES; page++) {
            List<TencentBar> bars;
            try {
                bars = page == 0
                    ? fetchPage(code, null, cursorEnd, qfq)
                    : fetchPage(code, from, cursorEnd, qfq);
            } catch (TencentHostsCoolingDownException e) {
                // 三入口同时不可用 = 限流语义：原样上抛专门类型，勿包成普通分页失败
                // （调用方据此等待重试，而不是当成"该股没数据"）
                throw e;
            } catch (Exception e) {
                // 分页中途失败：整段视为失败（不返回半截数据——半截会被当"已覆盖"推进水位线）
                LOG.warn("Tencent {} fetch failed for {} (page {}): {}",
                    qfq ? "qfq" : "day", code, page, e.getMessage());
                throw new IllegalStateException("tencent kline page failed: " + e.getMessage(), e);
            }
            if (bars.isEmpty()) {
                // 翻页途中全局熔断时 fetchPage 返回空 —— 这不是"历史到底了"，
                // 而是半截数据；必须显式失败，绝不能返回给 replace 路径。
                if (page > 0 && TencentRateLimiter.INSTANCE.isBlocked()) {
                    throw new PartialFetchException("tencent kline blocked mid-pagination: " + code);
                }
                complete = true;   // 真·无更多历史（或首屏无数据）
                break;
            }
            LocalDate first = bars.get(0).date();
            if (page > 0 && first.equals(prevFirst)) {
                throw new PartialFetchException("tencent kline pagination made no progress: " + code);
            }
            result.addAll(0, bars);
            if (bars.size() < PAGE_SIZE || !first.isAfter(from)) {
                complete = true;   // 已覆盖到起点（或源端只有这么多）
                break;
            }
            prevFirst = first;
            cursorEnd = first.minusDays(1);
        }
        if (!complete) {
            throw new PartialFetchException("tencent kline pagination exceeded MAX_PAGES: " + code);
        }
        // First page is intentionally requested without dates (to include today's
        // live bar), so a historical `to` would otherwise leak future bars back to
        // callers that asked for an old window. Keep the public range contract.
        result.removeIf(b -> (from != null && b.date().isBefore(from))
            || (to != null && b.date().isAfter(to)));
        return result;
    }

    /**
     * 拉取一段日线（qfq 或 raw）。{@code end} 为 null 时取最近 {@value #PAGE_SIZE} 根；
     * 否则取 ({@code start}, {@code end}] 区间内最新 {@value #PAGE_SIZE} 根。
     * 三入口轮换（每入口失败冷却 120s），三者都不可用才抛错。
     */
    private List<TencentBar> fetchPage(String code, LocalDate start, LocalDate end, boolean qfq)
            throws IOException, InterruptedException {
        if (TencentRateLimiter.INSTANCE.isBlocked()) return List.of();   // 全局熔断：走备用源
        String suffix = qfq ? ",qfq" : ","; // raw 模式需尾逗号（腾讯 bad params 校验）
        String param = start == null
            ? marketPrefix(code) + code + ",day,,," + PAGE_SIZE + suffix
            : marketPrefix(code) + code + ",day," + start + "," + end + "," + PAGE_SIZE + suffix;
        return callHosts(code, param, qfq ? "qfqday" : "day", false);
    }

    /**
     * 按 {@link #HOSTS} 顺序请求一个入口，失败/空响应 → 该入口冷却 120s 并换下一个。
     *
     * <p>返回空列表 = 入口**正常响应**但源端无此段（未上市/停牌区间/代码有误），
     * 原样返回交给调用方，不当作限流（否则会把"真无数据"当失败，永久跳过数据）。
     */
    private List<TencentBar> callHosts(String code, String param, String key, boolean index)
            throws IOException, InterruptedException {
        if (allHostsCoolingDown()) {
            // 进入时三入口都在冷却：一个请求都不发 —— 抛专门类型，调用方按限流等待重试
            throw coolingDown(code, true, coolingDetails());
        }
        var errors = new ArrayList<String>();
        boolean cooled = false;
        for (String host : HOSTS) {
            if (TencentRateLimiter.INSTANCE.isBlocked()) return List.of();   // 其它路径触发全局熔断
            long now = clock.getAsLong();
            Long downUntil = HOST_DOWN_UNTIL.get(host);
            if (downUntil != null && now < downUntil) {
                cooled = true;
                errors.add(host + ": 冷却中（剩余 " + (downUntil - now) / 1000 + "s）");
                continue;
            }
            TencentRateLimiter.INSTANCE.acquire();
            long startNanos = System.nanoTime();
            try {
                var resp = hostCall.call(host + FQKLINE_PATH + "?param=" + param);
                if (resp.status() != 200) {
                    // 501/403 等是**该入口**的 WAF/限流，不是 IP 封禁：只冷却该入口
                    markHostDown(host, "HTTP " + resp.status());
                    errors.add(host + ": HTTP " + resp.status());
                    continue;
                }
                var bars = index ? parseIndexPage(resp.body(), code)
                                 : parsePage(resp.body(), code, key);
                if (bars == null) {          // 风控页/坏 JSON：该入口不可用，换下一个
                    markHostDown(host, "bad payload");
                    errors.add(host + ": 响应不是正常 JSON（风控页？）");
                    continue;
                }
                HOST_DOWN_UNTIL.remove(host);          // 恢复正常即解除冷却
                TencentRateLimiter.INSTANCE.noteSuccess();
                LOG.debug("tencent kline {} hit host={} in {}ms", code, host,
                    (System.nanoTime() - startNanos) / 1_000_000L);
                return bars;
            } catch (InterruptedException e) {
                throw e;
            } catch (Exception e) {
                markHostDown(host, e.getMessage());
                errors.add(host + ": " + (e.getMessage() != null
                    ? e.getMessage() : e.getClass().getSimpleName()));
            }
        }
        // 三入口都试过且都不可用（全 501 / 全风控页 / 全网络失败）——同样是限流语义
        throw coolingDown(code, cooled, String.join("; ", errors));
    }

    /** 三入口不可用的统一日志 + 专门异常（文案保持既有口径，现有日志/告警不受影响）。 */
    private static TencentHostsCoolingDownException coolingDown(String code, boolean cooled,
                                                               String detail) {
        LOG.warn("tencent kline {} 三个入口均不可用{}: {}", code, cooled ? "（含冷却）" : "", detail);
        return new TencentHostsCoolingDownException("tencent kline 三入口均不可用: " + detail);
    }

    /** 各入口冷却剩余（与 callHosts 循环内的错误文案同格式）。 */
    private static String coolingDetails() {
        long now = clock.getAsLong();
        var parts = new ArrayList<String>(HOSTS.size());
        for (String host : HOSTS) {
            Long downUntil = HOST_DOWN_UNTIL.get(host);
            parts.add(host + ": 冷却中（剩余 "
                + (downUntil != null ? Math.max(0, downUntil - now) : 0) / 1000 + "s）");
        }
        return String.join("; ", parts);
    }

    /** 标记入口冷却（日志即"切换入口"的可观测证据）。 */
    private static void markHostDown(String host, String why) {
        HOST_DOWN_UNTIL.put(host, clock.getAsLong() + hostCooldownMs);
        LOG.info("tencent kline 入口切换：{} 冷却 {}s（{}）", host, hostCooldownMs / 1000,
            why != null ? why : "unknown");
    }

    private HostResponse sendRequest(String url) throws IOException, InterruptedException {
        var req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://gu.qq.com/")
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new HostResponse(resp.statusCode(), resp.body());
    }

    /** 熔断是否开启 — 调用方可据此跳过腾讯直接走备用源。
     *
     * <p><b>只反映全局熔断</b>，不含入口级冷却：{@code fetchPage}/{@code fetchIndexPage}
     * 里 {@code if (isBlocked()) return List.of()} 返回的空列表会被当成"源端无此段"
     * （推水位线 / 永久跳过），所以不能把入口冷却折进来。要判"此刻能不能打腾讯"
     * 请用 {@link #unavailableNow()}。 */
    public static boolean isBlocked() {
        return TencentRateLimiter.INSTANCE.isBlocked();
    }

    /** {@link #HOSTS} 里每个入口都还在冷却（各自 {@code HOST_DOWN_UNTIL} 晚于当前 clock）。 */
    public static boolean allHostsCoolingDown() {
        long now = clock.getAsLong();
        for (String host : HOSTS) {
            Long downUntil = HOST_DOWN_UNTIL.get(host);
            if (downUntil == null || now >= downUntil) return false;
        }
        return true;
    }

    /**
     * 此刻不要打腾讯（语义 = 按限流处理）：全局熔断，或三入口同时冷却。
     *
     * <p>调用方（采集/补采）据此等待重试或走备用源。<b>不要</b>把它塞进
     * {@link #isBlocked()}：那会让 {@code fetchPage} 把"暂时不可用"当成"源端无此段"
     * 返回空列表，把数据永久跳过（历史修过的坑）。
     */
    public static boolean unavailableNow() {
        return TencentRateLimiter.INSTANCE.isBlocked() || allHostsCoolingDown();
    }

    /** 解析响应；响应非正常 JSON（风控页等）返回 null 表示应重试。 */
    /** 源口径声明（出口即 canonical：非 688 手 / 688 股）。 */
    public static com.jujin.harness.market.normalize.SourceSpec spec() {
        return com.jujin.harness.market.normalize.Sources.TENCENT;
    }

    /** 解析（包可见：golden sample 测试）。响应键 day/qfqday，行 [date, open, close, high, low, volume]。 */
    static List<TencentBar> parsePage(String body, String code, String key) {
        JsonObject root = JsonUtils.parseObject(body);
        if (root == null) return null;
        JsonObject data = root.getObject("data");
        if (data == null) return null;
        JsonObject stock = data.getObject(marketPrefix(code) + code);
        // data={} 或缺少该标的：该入口响应异常（被限流时常返回空对象）→ 换入口
        if (stock == null) return null;
        var arr = stock.getArray(key);
        // 从未除权的标的（以及指数）只返回 day/week/month，此时复权价=原始价；
        // 但复权 key **存在且为空**时不能拿 day 顶（那是把原始价标成复权价）。
        if (arr == null && !"day".equals(key)) arr = stock.getArray("day");
        if (arr == null || arr.size() == 0) return List.of();

        var bars = new ArrayList<TencentBar>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            // 每行是嵌套数组: [date, open, close, high, low, volume]
            var row = arr.getArray(i);
            if (row == null || row.size() < 6) continue;
            try {
                bars.add(new TencentBar(
                    LocalDate.parse(row.getString(0)),
                    bd(row.getString(1)), bd(row.getString(3)), bd(row.getString(4)), bd(row.getString(2)),
                    bd(row.getString(5)).longValue()));
            } catch (Exception ignored) {
                // 跳过坏行
            }
        }
        return bars;
    }

    /** 腾讯市场前缀 — 单一真源收敛到 TickerNormalizer（旧双实现漂移是审计 5.1 根因）。 */
    static String marketPrefix(String code) {
        return com.jujin.harness.market.TickerNormalizer.marketPrefix(code);
    }

    // ═══════════════════════════════════════════════════════════════
    // 指数日线（独立命名空间，与个股 K 线彻底隔离）
    // ═══════════════════════════════════════════════════════════════

    /**
     * 腾讯指数日线 — 不区分前缀大小写。
     *
     * <p>指数走相同 fqkline 接口但参数不带复权后缀，响应键为 {@code day}
     * （个股 qfq 为 {@code qfqday}），行顺序同为 [date, open, close, high, low, volume]。
     * 指数无复权概念，直接落库。
     *
     * @param prefixedCode 带市场前缀的指数代码（如 {@code sh000906} / {@code SH000906}）
     * @return 升序日线；接口异常/无数据返回空列表（不抛）
     */
    public List<KLineBar> fetchIndex(String prefixedCode, LocalDate from, LocalDate to) {
        return timed("kline_index", () -> fetchIndex0(prefixedCode, from, to));
    }

    /** 原实现（计时包装见上）。 */
    private List<KLineBar> fetchIndex0(String prefixedCode, LocalDate from, LocalDate to) {
        String code = prefixedCode.toLowerCase();
        var result = new ArrayList<KLineBar>();
        LocalDate cursorEnd = to;
        LocalDate prevFirst = null;
        boolean complete = false;
        for (int page = 0; page < MAX_PAGES; page++) {
            List<TencentBar> bars;
            try {
                bars = fetchIndexPage(code, page == 0 ? null : from, cursorEnd);
            } catch (TencentHostsCoolingDownException e) {
                throw e;
            } catch (Exception e) {
                LOG.warn("Tencent index fetch failed for {} (page {}): {}", code, page, e.getMessage());
                if (page > 0) throw new PartialFetchException(
                    "tencent index page failed mid-pagination: " + code + " — " + e.getMessage());
                complete = true;
                break;
            }
            if (bars.isEmpty()) {
                if (page > 0 && TencentRateLimiter.INSTANCE.isBlocked()) {
                    throw new PartialFetchException("tencent index blocked mid-pagination: " + code);
                }
                complete = true;
                break;
            }
            LocalDate first = bars.get(0).date();
            if (page > 0 && first.equals(prevFirst)) {
                throw new PartialFetchException("tencent index pagination made no progress: " + code);
            }
            result.addAll(0, bars);
            if (bars.size() < PAGE_SIZE || !first.isAfter(from)) {
                complete = true;
                break;
            }
            prevFirst = first;
            cursorEnd = first.minusDays(1);
        }
        if (!complete) {
            throw new PartialFetchException("tencent index pagination exceeded MAX_PAGES: " + code);
        }
        result.removeIf(b -> (from != null && b.date().isBefore(from))
            || (to != null && b.date().isAfter(to)));
        return result;
    }

    /** 拉取一段指数日线（{@code end} 为 null 取最近 {@value #PAGE_SIZE} 根）——同样三入口轮换。 */
    private List<TencentBar> fetchIndexPage(String coded, LocalDate start, LocalDate end)
            throws IOException, InterruptedException {
        if (TencentRateLimiter.INSTANCE.isBlocked()) return List.of();
        // 指数无复权，但腾讯接口必须带复权后缀（否则 bad params）；
        // 指数响应键仍为 day（比 qfqday 多出 prec/version 字段）
        String param = start == null
            ? coded + ",day,,," + PAGE_SIZE + ",qfq"
            : coded + ",day," + start + "," + end + "," + PAGE_SIZE + ",qfq";
        return callHosts(coded, param, "day", true);
    }

    /** 解析指数响应 — 键名 {@code day}，行格式同 qfqday（volume 可能带小数）。 */
    private static List<TencentBar> parseIndexPage(String body, String coded) {
        JsonObject root = JsonUtils.parseObject(body);
        if (root == null) return null;
        JsonObject data = root.getObject("data");
        if (data == null) return null;
        JsonObject stock = data.getObject(coded);
        if (stock == null) return null;   // 空 data 对象=该入口异常 → 换入口
        var arr = stock.getArray("day");
        if (arr == null || arr.size() == 0) return List.of();

        var bars = new ArrayList<TencentBar>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            var row = arr.getArray(i);
            if (row == null || row.size() < 6) continue;
            try {
                bars.add(new TencentBar(
                    LocalDate.parse(row.getString(0)),
                    bd(row.getString(1)), bd(row.getString(3)), bd(row.getString(4)), bd(row.getString(2)),
                    (long) Math.floor(bd(row.getString(5)).doubleValue())));
            } catch (Exception ignored) {
                // 跳过坏行
            }
        }
        return bars;
    }

    private static BigDecimal bd(String s) {
        try {
            return new BigDecimal(s.trim());
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
    }
}
