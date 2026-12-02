package com.jujin.harness.market.client;

import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.http.HttpClientFacade;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.http.HttpRequest;
import java.net.URI;
import java.time.Duration;

/**
 * Fetches A-share fund flow and northbound capital data from East Money push2 API.
 * Zero auth required. Follows the same HTTP pattern as NewsClient and quote clients.
 */
public final class FundFlowClient {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(FundFlowClient.class);

    private static final String FUND_FLOW_API =
        "https://push2.eastmoney.com/api/qt/stock/fflow/daykline/get";
    private static final String NORTHBOUND_API =
        "https://push2.eastmoney.com/api/qt/kamt.kline/get";
    // 新浪资金流: push2 CDN封锁备份 — 返回主力净流入/流出/占比/强度
    private static final String SINA_FLOW_API =
        "https://vip.stock.finance.sina.com.cn/quotes_service/api/json_v2.php/MoneyFlow.ssl_qsfx_zjlrqs";

    private final com.jujin.harness.market.http.HttpClientFacade http;

    @Inject
    public FundFlowClient(com.jujin.harness.market.http.HttpClientFacade http) {
        this.http = http;
    }

    /** Structured fund flow + northbound data for a CN stock. */
    public record FundFlowData(
        String code,
        String name,
        BigDecimal curPrice,         // 现价
        BigDecimal mainFlow,          // 主力净流入(亿), positive=流入
        String mainDirection,         // 主力流入 / 主力流出 / 无明显信号
        BigDecimal northbound,       // 北向资金净买入(亿)
        BigDecimal totalShares,       // 总股本(亿股)
        BigDecimal turnover,          // 换手率(%)
        BigDecimal changePct,          // 涨跌幅(%)
        String date,                  // 数据日期（东财 klines 首列 / 新浪 opendate，通常滞后 1 天）
        String source                 // 实际服务源：eastmoney / sina（三件套要如实报，不冒充首选）
    ) {}

    /**
     * Fetch fund flow data for a CN stock code (e.g. "600519").
     */
    public FundFlowData fetch(String code) {
        try {
            EmRateLimiter.INSTANCE.acquire();
            String secid = secid(code);
            String url = FUND_FLOW_API + "?secid=" + secid +
                "&fields1=f1,f2,f3,f7&fields2=f51,f52,f53,f54,f55,f56,f57&lmt=1";
            var req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA)
                .header("Referer", "https://quote.eastmoney.com/")
                .GET().build();
            var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                var data = parseFundFlow(code, resp.body());
                if (data != null) return data;
            }
        } catch (Exception e) {
            LOG.debug("EastMoney fund flow failed for {}: {}", code, e.getMessage());
        }
        // push2 CDN 封锁 → 新浪备用
        return fetchSina(code);
    }

    /** 新浪资金流 API: push2 CDN 封锁时的备份。 */
    private FundFlowData fetchSina(String code) {
        try {
            String prefix = com.jujin.harness.market.TickerNormalizer.marketPrefix(code);
            String url = SINA_FLOW_API + "?daima=" + prefix + code;
            var req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA)
                .GET().build();
            var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) return null;
            return parseSinaFlow(code, resp.body());
        } catch (Exception e) {
            return null; // 新浪也挂了, 无数据
        }
    }

    private FundFlowData parseSinaFlow(String code, String body) {
        // 新浪返回 JSON 数组, 第一条最新
        try {
            var arr = com.jujin.freeway.commons.json.JsonUtils.parseArray(body);
            if (arr == null || arr.size() == 0) return null;
            var obj = arr.getObject(0);
            if (obj == null) return null;
            // r0_net: 主力净流入(元)
            String r0 = obj.getString("r0_net");
            BigDecimal mainFlow = r0 != null ? new BigDecimal(r0).divide(new BigDecimal("100000000"), 2, RoundingMode.HALF_UP) : BigDecimal.ZERO;
            String direction = mainFlow.compareTo(BigDecimal.ZERO) > 0 ? "主力流入"
                : mainFlow.compareTo(BigDecimal.ZERO) < 0 ? "主力流出" : "无明显信号";
            // 只取主力净流入与数据日；量纲不一致的字段（changeratio 是小数比率）不冒充 eastmoney 口径
            return new FundFlowData(code, null, null, mainFlow, direction,
                null, null, null, null, obj.getString("opendate"), "sina");
        } catch (Exception e) { return null; }
    }

    private FundFlowData parseFundFlow(String code, String body) {
        JsonObject root = JsonUtils.parseObject(body);
        if (root == null) return null;
        JsonObject data = root.getObject("data");
        if (data == null) return null;

        String stockCode = data.getString("code");
        String stockName = data.getString("name");
        var klines = data.getArray("klines");
        if (klines == null || klines.size() == 0) return null;

        // kline format: "date,main_net,super_large,large,medium,small"
        String[] f = klines.getString(0).split(",");
        if (f.length < 6) return null;

        // f[1]: main force net flow (元 → 亿)
        BigDecimal mainFlow = bdDiv(f[1], 100000000);

        String direction;
        if (mainFlow != null && mainFlow.compareTo(BigDecimal.ZERO) > 0) direction = "主力流入";
        else if (mainFlow != null && mainFlow.compareTo(BigDecimal.ZERO) < 0) direction = "主力流出";
        else direction = "无明显信号";

        return new FundFlowData(stockCode, stockName, null, mainFlow, direction,
            null, null, null, null, f[0], "eastmoney");
    }

    /**
     * Fetch daily northbound flow summary (沪股通 + 深股通 net inflow).
     */
    public BigDecimal fetchNorthboundNet() throws IOException, InterruptedException {
        EmRateLimiter.INSTANCE.acquire();
        String url = NORTHBOUND_API +
            "?fields1=f1,f2,f3,f4&fields2=f51,f52,f53,f54&klt=101&lmt=1";

        var req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://data.eastmoney.com/")
            .GET().build();

        var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) return null;

        JsonObject root = JsonUtils.parseObject(resp.body());
        if (root == null) return null;
        JsonObject data = root.getObject("data");
        if (data == null) return null;

        // hk2sh: ["date,net_sh,balance_sh,accum_sh"]
        var sh = data.getArray("hk2sh");
        var sz = data.getArray("hk2sz");
        BigDecimal net = BigDecimal.ZERO;
        if (sh != null && sh.size() > 0) {
            String[] parts = sh.getString(0).split(",");
            if (parts.length >= 2) net = net.add(bd(parts[1]));
        }
        if (sz != null && sz.size() > 0) {
            String[] parts = sz.getString(0).split(",");
            if (parts.length >= 2) net = net.add(bd(parts[1]));
        }
        // 2024-08-19 起北向每日净买入停止披露：该接口返回全 0，不能当成"净流入 0"展示。
        if (net.compareTo(BigDecimal.ZERO) == 0) return null;
        // Convert from 元 to 亿
        return net.divide(new BigDecimal("100000000"), 2, RoundingMode.HALF_UP);
    }

    /** Format fund flow data as structured text for LLM consumption. */
    public static String format(FundFlowData d, BigDecimal northboundMarket) {
        if (d == null) return "资金流向数据暂不可用。";
        StringBuilder sb = new StringBuilder();
        sb.append("个股资金流向（来源：")
          .append("sina".equals(d.source()) ? "新浪" : "东方财富").append("）:\n");
        if (d.name() != null) sb.append("  股票: ").append(d.name()).append(" (").append(d.code()).append(")\n");
        if (d.curPrice() != null) sb.append("  现价: ").append(d.curPrice()).append("元\n");
        if (d.mainDirection() != null) sb.append("  主力方向: ").append(d.mainDirection()).append("\n");
        if (d.turnover() != null) sb.append("  换手率: ").append(d.turnover()).append("%\n");
        if (d.changePct() != null) sb.append("  涨跌幅: ").append(d.changePct()).append("%\n");
        if (d.northbound() != null) sb.append("  北向资金(个股): ").append(d.northbound()).append("亿\n");
        if (d.totalShares() != null) sb.append("  总股本: ").append(d.totalShares()).append("亿股\n");
        if (northboundMarket != null) {
            sb.append("\n市场北向资金（沪股通+深股通当日净流入）:\n");
            sb.append("  ").append(northboundMarket).append("亿\n");
        }
        return sb.toString();
    }

    // ── helpers ──────────────────────────────────────────────

    private static String secid(String code) {
        if ("1".equals(com.jujin.harness.market.TickerNormalizer.eastMoneyMarket(code))) return com.jujin.harness.market.TickerNormalizer.eastMoneySecid(code);
        return "0." + code;
    }

    /** Parse string to BigDecimal and divide by divisor. */
    private static BigDecimal bdDiv(String s, int divisor) {
        if (s == null || s.isBlank() || "-".equals(s)) return null;
        try {
            return new BigDecimal(s).divide(new BigDecimal(String.valueOf(divisor)),
                2, RoundingMode.HALF_UP);
        } catch (Exception e) { return null; }
    }

    private static BigDecimal bd(String s) {
        if (s == null || s.isBlank() || "-".equals(s)) return BigDecimal.ZERO;
        return new BigDecimal(s);
    }
}
