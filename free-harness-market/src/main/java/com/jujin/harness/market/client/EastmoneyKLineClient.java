package com.jujin.harness.market.client;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.market.health.SourceHealth;
import com.jujin.harness.market.http.HttpClientFacade;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 东财日线客户端 — 腾讯熔断/禁用时的**深度备源**（push2his，可回溯全史）。
 *
 * <p>接口：{@code push2his.eastmoney.com/api/qt/stock/kline/get}，{@code klt=101} 日线、
 * {@code beg/end} 精确区间。响应 {@code data.klines} 为逗号串：
 * <b>日期,开,收,高,低,成交量,成交额</b>（注意第 3 列是收盘）。
 *
 * <p><b>口径（2026-11-20 实测对齐）</b>：
 * <ul>
 *   <li>{@code fqt=0}（不复权）——与库内 {@code NONE} 口径一致；实测 {@code fqt=1} 是前复权，
 *       与库内 raw 差一个分红缩放（600519 2024-11-18 收 1559 vs qfq 1455.54），
 *       直接写入会破坏锚点链，AnchorValidator 也会一律判失败</li>
 *   <li>成交量单位 = <b>手</b>（与库内一致：600519 2024-11-18 实测 27092，库内同为 27092）</li>
 *   <li>成交额单位 = 元（与库内 amount 同量纲）</li>
 * </ul>
 *
 * <p>限流：走 {@link EmRateLimiter}（东财全局 1s+抖动）；健康台账 source={@code eastmoney}、
 * op={@code kline_day}。北交所（bj）push2his secid 约定未验证 → {@link #supports} 返回 false。
 */
public final class EastmoneyKLineClient {

    private static final Logger LOG = LoggerFactory.getLogger(EastmoneyKLineClient.class);

    static final String URL = "https://push2his.eastmoney.com/api/qt/stock/kline/get";
    private static final DateTimeFormatter BASIC = DateTimeFormatter.BASIC_ISO_DATE;

    private final HttpClientFacade http;

    public EastmoneyKLineClient() {
        this(HttpClientFacade.defaultInstance());
    }

    @Inject
    public EastmoneyKLineClient(HttpClientFacade http) {
        this.http = http;
    }

    /** 单根日线（raw；volume 手、amount 元）。 */
    public record EmBar(LocalDate date, BigDecimal open, BigDecimal high, BigDecimal low,
                        BigDecimal close, long volume, BigDecimal amount) implements KLineBar {
        @Override public BigDecimal amount() { return amount; }
        @Override public String adjust() { return "NONE"; }
    }

    /** 源口径声明：成交量全板块=手（688 需 ×100 换成股，由 BarNormalizer 做）；成交额=元。 */
    public static com.jujin.harness.market.normalize.SourceSpec spec() {
        return com.jujin.harness.market.normalize.Sources.EASTMONEY;
    }

    /**
     * 深源支持的市场：沪深可用；北交所暂不支持。
     *
     * <p>2026-11-21：参考项目记录 push2 的 secid `m=0` 理论覆盖北交所（920982→0.920982），
     * 但本机当日 push2his 的 {@code kline/get} 接口签名正处于封禁期（连接被重置），**无法实测** → 维持拒绝；
     * 解封后按 `0.920xxx` 实测确认再放开（见 docs/data-layer-v3.md §5.8）。
     */
    public static boolean supports(String code) {
        return code != null && !"bj".equals(TickerNormalizer.marketPrefix(code));
    }

    /**
     * 拉取 [from, to] 的**不复权**日线。
     *
     * <p>空列表 = 源端无此段或区间非法；网络/HTTP 异常抛 IOException（调用方决定退避/切源）。
     */
    public List<KLineBar> fetchDay(String code, LocalDate from, LocalDate to) throws Exception {
        if (!supports(code)) return List.of();
        // 封禁恢复窗口内**一个请求都不发**：2026-11-21 实测东财按**接口签名**封
        // （本方法用的 push2his /api/qt/stock/kline/get 被封；同 host 的 trends2/fflow 正常，
        //  clist 也是行业 fs=m:90+t:2 封、概念 fs=m:90+t:3 正常），反复重探可能延长封禁。
        // 窗口到期后 available 自动变 true，这一句即"探针"入口。
        if (!SourceHealth.available("eastmoney", "kline_day")) {
            throw new java.io.IOException("eastmoney kline 封禁恢复窗口内（不发请求）");
        }
        long start = System.nanoTime();
        try {
            EmRateLimiter.INSTANCE.acquire();
            String url = URL + "?secid=" + TickerNormalizer.eastMoneySecid(code)
                + "&fields1=f1,f2,f3,f4,f5&fields2=f51,f52,f53,f54,f55,f56,f57"
                + "&klt=101&fqt=0"
                + "&beg=" + from.format(BASIC) + "&end=" + to.format(BASIC);
            var req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", DataUtils.UA)
                .header("Referer", "https://quote.eastmoney.com/")
                .GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new java.io.IOException("eastmoney kline HTTP " + resp.statusCode());
            }
            if (isFailurePayload(resp.body())) {
                // rc≠0 / 无 data / 非 JSON（风控页）：这是**失败**，不是"源端无此段"
                throw new java.io.IOException("eastmoney kline bad payload（rc≠0 或无 data）");
            }
            var bars = parse(resp.body());
            SourceHealth.record("eastmoney", "kline_day", true,
                (System.nanoTime() - start) / 1_000_000L, null);
            return bars;
        } catch (Exception e) {
            SourceHealth.record("eastmoney", "kline_day", false,
                (System.nanoTime() - start) / 1_000_000L,
                e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            LOG.debug("eastmoney kline fetch failed for {}: {}", code, e.getMessage());
            throw e;
        }
    }

    /**
     * 是否为"失败响应"（纯函数，可测）：非 JSON / rc≠0 / 缺 data。
     * 只有 {@code rc=0 且 data.klines 存在但为空} 才是"源端确无此段"。
     */
    public static boolean isFailurePayload(String body) {
        com.jujin.freeway.commons.json.JsonObject root;
        try {
            root = JsonUtils.parseObject(body);
        } catch (Exception e) {
            return true;
        }
        if (root == null) return true;
        Integer rc = root.getInt("rc");
        if (rc != null && rc != 0) return true;
        return root.getObject("data") == null;
    }

    /**
     * 解析响应（纯函数，固定样例可测）。
     * klines 每行：{@code 日期,开,收,高,低,成交量,成交额}。
     */
    static List<KLineBar> parse(String body) {
        com.jujin.freeway.commons.json.JsonObject root;
        try {
            root = JsonUtils.parseObject(body);   // 风控页/HTML → 解析异常按空处理
        } catch (Exception e) {
            return List.of();
        }
        if (root == null) return List.of();
        var data = root.getObject("data");
        if (data == null) return List.of();
        var arr = data.getArray("klines");
        if (arr == null) return List.of();
        var out = new ArrayList<KLineBar>();
        for (int i = 0; i < arr.size(); i++) {
            String line = arr.getString(i);
            if (line == null) continue;
            String[] f = line.split(",");
            if (f.length < 7) continue;
            try {
                out.add(new EmBar(LocalDate.parse(f[0].trim()),
                    new BigDecimal(f[1].trim()), new BigDecimal(f[3].trim()),
                    new BigDecimal(f[4].trim()), new BigDecimal(f[2].trim()),
                    Long.parseLong(f[5].trim()), new BigDecimal(f[6].trim())));
            } catch (Exception e) {
                LOG.debug("skip bad eastmoney kline row: {}", line);
            }
        }
        return out;
    }
}
