package com.jujin.freeway.agent.data;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Fetches A-share fund flow and northbound capital data from East Money push2 API.
 * Zero auth required. Follows the same HTTP pattern as NewsClient and quote clients.
 */
public final class FundFlowClient {

    private static final String FUND_FLOW_API =
        "https://push2.eastmoney.com/api/qt/stock/fflow/kline/get";
    private static final String NORTHBOUND_API =
        "https://push2.eastmoney.com/api/qt/kamt.kline/get";

    private final HttpClient http;

    public FundFlowClient() {
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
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
        BigDecimal changePct          // 涨跌幅(%)
    ) {}

    /**
     * Fetch fund flow data for a CN stock code (e.g. "600519").
     */
    public FundFlowData fetch(String code) throws IOException, InterruptedException {
        String secid = secid(code);
        // Use fflow/kline/get endpoint (push2.eastmoney.com/api/qt/stock/get is geo-blocked)
        String url = FUND_FLOW_API + "?secid=" + secid +
            "&fields1=f1,f2,f3,f7&fields2=f51,f52,f53,f54,f55,f56,f57&klt=1&lmt=1";

        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                var req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36")
                    .header("Referer", "https://quote.eastmoney.com/")
                    .GET().build();
                var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() == 200) return parseFundFlow(code, resp.body());
            } catch (IOException e) {
                if (attempt == 1) throw e;
                Thread.sleep(500);
            }
        }
        return null;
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
        // f[2]: super large order net (元)
        BigDecimal superLarge = bdDiv(f[2], 100000000);
        // f[3]: large order net (元)
        BigDecimal large = bdDiv(f[3], 100000000);
        // f[4]: medium order net (元)
        BigDecimal medium = bdDiv(f[4], 100000000);
        // f[5]: small order net (元)
        BigDecimal small = bdDiv(f[5], 100000000);

        String direction;
        if (mainFlow != null && mainFlow.compareTo(BigDecimal.ZERO) > 0) direction = "主力流入";
        else if (mainFlow != null && mainFlow.compareTo(BigDecimal.ZERO) < 0) direction = "主力流出";
        else direction = "无明显信号";

        return new FundFlowData(stockCode, stockName, null, mainFlow, direction,
            null, null, null, null);
    }

    /**
     * Fetch daily northbound flow summary (沪股通 + 深股通 net inflow).
     */
    public BigDecimal fetchNorthboundNet() throws IOException, InterruptedException {
        String url = NORTHBOUND_API +
            "?fields1=f1,f2,f3,f4&fields2=f51,f52,f53,f54&klt=101&lmt=1";

        var req = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
            .header("User-Agent", "Mozilla/5.0")
            .header("Referer", "https://data.eastmoney.com/")
            .GET().build();

        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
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
        // Convert from 元 to 亿
        return net.divide(new BigDecimal("100000000"), 2, RoundingMode.HALF_UP);
    }

    /** Format fund flow data as structured text for LLM consumption. */
    public static String format(FundFlowData d, BigDecimal northboundMarket) {
        if (d == null) return "资金流向数据暂不可用。";
        StringBuilder sb = new StringBuilder();
        sb.append("个股资金流向（来源：东方财富）:\n");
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
        if (code.startsWith("6") || code.startsWith("9")) return "1." + code;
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
