package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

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

    /** 单段最多 K 线根数（腾讯服务端上限，实测 640）。 */
    private static final int PAGE_SIZE = 640;

    /** 分段安全上限，防接口异常导致死循环。 */
    private static final int MAX_PAGES = 12;

    /** 全局限速 — 相邻请求最小间隔（所有实例共享。实测持续 ~10 req/s 约 20 分钟
     *  即触发风控 501；5 req/s + 批次冷却更稳）。此处取 400ms（≤2.5 req/s 串行）。 */
    private static final long MIN_REQUEST_INTERVAL_MS = 400;

    /** 触发风控后的全局熔断冷却时长 — 避免 8 线程重采等场景把源打爆。 */
    private static final long BLOCK_COOLDOWN_MS = 30_000;

    private static volatile long lastRequestAt = 0L;

    /** 风控熔断截止时间戳 — 全局生效，期间所有请求先冷却。 */
    private static volatile long blockedUntilMs = 0L;

    private final HttpClient http;

    public TencentKLineClient() {
        this.http = DataUtils.HTTP;
    }

    /** 腾讯前复权日线 — date/open/high/low/close/volume（无 amount）。 */
    public record TencentBar(LocalDate date, BigDecimal open, BigDecimal high,
                             BigDecimal low, BigDecimal close, long volume) implements KLineBar {}

    /**
     * 拉取前复权日线，从 {@code from}（含）到 {@code to}（含）。
     * 分段翻页：第一段取最近 {@value #PAGE_SIZE} 根，随后按区间向前翻，
     * 直到覆盖 {@code from} 或取完。返回升序。
     *
     * @return 升序 K 线；接口异常/无数据返回空列表（不抛）
     */
    public List<KLineBar> fetchQfq(String code, LocalDate from, LocalDate to) {
        var result = new ArrayList<KLineBar>();
        LocalDate cursorEnd = to;
        LocalDate prevFirst = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            List<TencentBar> bars;
            try {
                bars = page == 0
                    ? fetchPage(code, null, cursorEnd)
                    : fetchPage(code, from, cursorEnd);
            } catch (Exception e) {
                LOG.warn("Tencent qfq fetch failed for {} (page {}): {}", code, page, e.getMessage());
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

    /**
     * 拉取一段 qfq 日线。{@code end} 为 null 时取最近 {@value #PAGE_SIZE} 根；
     * 否则取 ({@code start}, {@code end}] 区间内最新 {@value #PAGE_SIZE} 根。
     * 失败（网络/风控 501/解析失败）重试 3 次，退避 2s/4s。
     */
    private List<TencentBar> fetchPage(String code, LocalDate start, LocalDate end)
            throws IOException, InterruptedException {
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) Thread.sleep(2000L * attempt); // 退避 2s/4s
            rateLimit();
            String param = start == null
                ? marketPrefix(code) + code + ",day,,," + PAGE_SIZE + ",qfq"
                : marketPrefix(code) + code + ",day," + start + "," + end + "," + PAGE_SIZE + ",qfq";
            var req = HttpRequest.newBuilder()
                .uri(URI.create(FQKLINE_URL + "?param=" + param))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", DataUtils.UA)
                .header("Referer", "https://gu.qq.com/")
                .GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) {
                noteBlock(); // 风控/限流 → 触发全局熔断冷却，再重试
                continue;
            }
            var bars = parsePage(resp.body(), code);
            if (bars == null) continue; // 解析失败（疑似验证页）→ 重试
            return bars; // 正常响应（含"真无数据"的空列表）
        }
        return List.of();
    }

    /** 全局限速：保证相邻请求 ≥ {@value #MIN_REQUEST_INTERVAL_MS}ms（跨线程/实例），
     *  且在风控熔断期内先冷却。 */
    private static synchronized void rateLimit() throws InterruptedException {
        long now = System.currentTimeMillis();
        long target = Math.max(lastRequestAt + MIN_REQUEST_INTERVAL_MS, blockedUntilMs);
        if (target > now) Thread.sleep(target - now);
        lastRequestAt = System.currentTimeMillis();
    }

    /** 检测到风控/限流 → 设置全局熔断截止（只延长不缩短，多线程安全）。 */
    private static void noteBlock() {
        synchronized (TencentKLineClient.class) {
            long until = System.currentTimeMillis() + BLOCK_COOLDOWN_MS;
            if (until > blockedUntilMs) {
                blockedUntilMs = until;
                LOG.warn("Tencent qfq rate-limit detected — cooling down {}s",
                    BLOCK_COOLDOWN_MS / 1000);
            }
        }
    }

    /** 熔断是否开启 — 调用方可据此跳过腾讯直接走备用源（避免每个请求都等 30s 冷却）。 */
    public static boolean isBlocked() {
        return blockedUntilMs > System.currentTimeMillis();
    }

    /** 解析响应；响应非正常 JSON（风控页等）返回 null 表示应重试。 */
    private static List<TencentBar> parsePage(String body, String code) {
        JsonObject root = JsonUtils.parseObject(body);
        if (root == null) return null;
        JsonObject data = root.getObject("data");
        if (data == null) return null;
        JsonObject stock = data.getObject(marketPrefix(code) + code);
        if (stock == null) return List.of();
        var arr = stock.getArray("qfqday");
        if (arr == null || arr.size() == 0) return List.of();

        var bars = new ArrayList<TencentBar>(arr.size());
        for (int i = 0; i < arr.size(); i++) {
            // qfqday 每行是嵌套数组: [date, open, close, high, low, volume]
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

    /** 腾讯市场前缀：6/9 → sh，0/2/3 → sz，8/4/920 → bj。 */
    static String marketPrefix(String code) {
        if (code.startsWith("920") || code.startsWith("8") || code.startsWith("4")) return "bj";
        char first = code.charAt(0);
        return (first == '6' || first == '9') ? "sh" : "sz";
    }

    private static BigDecimal bd(String s) {
        try {
            return new BigDecimal(s.trim());
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
    }
}
