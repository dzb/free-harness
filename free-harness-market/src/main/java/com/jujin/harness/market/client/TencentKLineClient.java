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
 * <p>接口：{@code web.ifzq.gtimg.cn/appstock/app/fqkline/get}，
 * 支持日期区间分段（每段最多 ~640 根）。qfq 为前复权口径（以最新价为准绳，
 * 历史价随除权滚动调整）；腾讯服务端对前复权为负的历史 K 线（长期高分红股
 * 早期被摊薄为负价）直接不返回，因此有效历史深度即正价区间。
 *
 * <p>注意：腾讯 qfq 响应无成交额字段（{@link TencentBar#amount()} 恒为 ZERO）——
 * 消费方如需 amount 需从其他源（如本地存量数据）合并。
 */
public final class TencentKLineClient {

    private static final Logger LOG = LoggerFactory.getLogger(TencentKLineClient.class);

    private static final String FQKLINE_URL =
        "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get";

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
        if (com.jujin.harness.kernel.CollectSettings.tencentDisabled()) return List.of();
        var result = new ArrayList<KLineBar>();
        LocalDate cursorEnd = to;
        LocalDate prevFirst = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            List<TencentBar> bars;
            try {
                bars = page == 0
                    ? fetchPage(code, null, cursorEnd, qfq)
                    : fetchPage(code, from, cursorEnd, qfq);
            } catch (Exception e) {
                // 分页中途失败：整段视为失败（不返回半截数据——半截会被当"已覆盖"推进水位线）
                LOG.warn("Tencent {} fetch failed for {} (page {}): {}",
                    qfq ? "qfq" : "day", code, page, e.getMessage());
                throw new IllegalStateException("tencent kline page failed: " + e.getMessage(), e);
            }
            if (bars.isEmpty()) break;
            LocalDate first = bars.get(0).date();
            if (page > 0 && first.equals(prevFirst)) break; // 服务端无进展，防死循环
            result.addAll(0, bars);
            if (bars.size() < PAGE_SIZE || !first.isAfter(from)) break; // 已覆盖到起点
            prevFirst = first;
            cursorEnd = first.minusDays(1);
        }
        return result;
    }

    /**
     * 拉取一段日线（qfq 或 raw）。{@code end} 为 null 时取最近 {@value #PAGE_SIZE} 根；
     * 否则取 ({@code start}, {@code end}] 区间内最新 {@value #PAGE_SIZE} 根。
     * 失败（网络/风控 501/解析失败）重试 3 次，退避 2s/4s。
     */
    private List<TencentBar> fetchPage(String code, LocalDate start, LocalDate end, boolean qfq)
            throws IOException, InterruptedException {
        String lastError = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            // 熔断打开即弃本轮 — 旧实现继续 acquire() 会睡满冷却(最长10min)×尝试数,
            // 中途被封时把整批采集拖死在腾讯路径上(2026-09 实机: warmup 卡 600s)。
            // 直接返回空, 调用方凭 isBlocked 门已走备用源。
            if (TencentRateLimiter.INSTANCE.isBlocked()) return List.of();
            if (attempt > 0) Thread.sleep(2000L * attempt); // 退避 2s/4s
            TencentRateLimiter.INSTANCE.acquire();
            String suffix = qfq ? ",qfq" : ","; // raw 模式需尾逗号（腾讯 bad params 校验）
            String param = start == null
                ? marketPrefix(code) + code + ",day,,," + PAGE_SIZE + suffix
                : marketPrefix(code) + code + ",day," + start + "," + end + "," + PAGE_SIZE + suffix;
            var req = HttpRequest.newBuilder()
                .uri(URI.create(FQKLINE_URL + "?param=" + param))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", DataUtils.UA)
                .header("Referer", "https://gu.qq.com/")
                .GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

            if (resp.statusCode() != 200) {
                TencentRateLimiter.INSTANCE.noteStatus(resp.statusCode()); // 风控码才升级熔断，其余非 200 仅重试不惩罚全局
                lastError = "HTTP " + resp.statusCode();
                continue;
            }
            var bars = parsePage(resp.body(), code, qfq ? "qfqday" : "day");
            if (bars == null) {           // 解析失败（疑似验证页/网关页）→ 重试
                lastError = "bad payload";
                continue;
            }
            TencentRateLimiter.INSTANCE.noteSuccess(); // 正常响应（含"真无数据"的空列表）
            return bars;
        }
        // 重试耗尽：只有"真的被封控"才返回空（调用方按限流处理）；
        // 其它失败（网络/超时/坏页）必须抛错——**不能伪装成"源端无此段"**（会永久跳过数据）
        if (TencentRateLimiter.INSTANCE.isBlocked()) return List.of();
        throw new IllegalStateException("tencent kline failed after retries"
            + (lastError != null ? ": " + lastError : ""));
    }

    /** 熔断是否开启 — 调用方可据此跳过腾讯直接走备用源。 */
    public static boolean isBlocked() {
        return TencentRateLimiter.INSTANCE.isBlocked();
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
        if (stock == null) return List.of();
        var arr = stock.getArray(key);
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
        for (int page = 0; page < MAX_PAGES; page++) {
            List<TencentBar> bars;
            try {
                bars = fetchIndexPage(code, page == 0 ? null : from, cursorEnd);
            } catch (Exception e) {
                LOG.warn("Tencent index fetch failed for {} (page {}): {}", code, page, e.getMessage());
                break;
            }
            if (bars.isEmpty()) break;
            LocalDate first = bars.get(0).date();
            if (page > 0 && first.equals(prevFirst)) break; // 服务端无进展，防死循环
            result.addAll(0, bars);
            if (bars.size() < PAGE_SIZE || !first.isAfter(from)) break; // 已覆盖到起点
            prevFirst = first;
            cursorEnd = first.minusDays(1);
        }
        return result;
    }

    /** 拉取一段指数日线（{@code end} 为 null 取最近 {@value #PAGE_SIZE} 根）。 */
    private List<TencentBar> fetchIndexPage(String coded, LocalDate start, LocalDate end)
            throws IOException, InterruptedException {
        for (int attempt = 0; attempt < 3; attempt++) {
            // 熔断打开即弃本轮 — 旧实现继续 acquire() 会睡满冷却(最长10min)×尝试数,
            // 中途被封时把整批采集拖死在腾讯路径上(2026-09 实机: warmup 卡 600s)。
            // 直接返回空, 调用方凭 isBlocked 门已走备用源。
            if (TencentRateLimiter.INSTANCE.isBlocked()) return List.of();
            if (attempt > 0) Thread.sleep(2000L * attempt); // 退避 2s/4s
            TencentRateLimiter.INSTANCE.acquire();
            // 指数无复权，但腾讯接口必须带复权后缀（否则 bad params）；
            // 指数响应键仍为 day（比 qfqday 多出 prec/version 字段）
            String param = start == null
                ? coded + ",day,,," + PAGE_SIZE + ",qfq"
                : coded + ",day," + start + "," + end + "," + PAGE_SIZE + ",qfq";
            var req = HttpRequest.newBuilder()
                .uri(URI.create(FQKLINE_URL + "?param=" + param))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", DataUtils.UA)
                .header("Referer", "https://gu.qq.com/")
                .GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                TencentRateLimiter.INSTANCE.noteStatus(resp.statusCode()); // 风控码才升级熔断，其余非 200 仅重试不惩罚全局
                continue;
            }
            var bars = parseIndexPage(resp.body(), coded);
            if (bars == null) continue; // 解析失败 → 重试
            TencentRateLimiter.INSTANCE.noteSuccess();
            return bars;
        }
        return List.of();
    }

    /** 解析指数响应 — 键名 {@code day}，行格式同 qfqday（volume 可能带小数）。 */
    private static List<TencentBar> parseIndexPage(String body, String coded) {
        JsonObject root = JsonUtils.parseObject(body);
        if (root == null) return null;
        JsonObject data = root.getObject("data");
        if (data == null) return null;
        JsonObject stock = data.getObject(coded);
        if (stock == null) return List.of();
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
