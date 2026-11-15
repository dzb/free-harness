package com.jujin.harness.market.client;

import com.jujin.harness.market.Board;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.http.AgentHttpClient;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * A-stock signal data: Dragon Tiger Board, consensus EPS, concept blocks.
 * All from East Money free APIs — zero auth required.
 */
public final class SignalDataClient {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(SignalDataClient.class);

    /** 东财 push2 接口可用 host 轮换表 — push2 网络不通时回退 push2delay（同接口延迟行情）。 */
    private static final String[] EASTMONEY_HOSTS = {
        "https://push2.eastmoney.com",
        "https://push2delay.eastmoney.com",
    };

    private record EmResponse(int status, String body) {}

    /**
     * 东财 push2 接口统一访问：按 host 轮换，首个成功响应即返回。
     * 全部失败抛出最后一个 IOException（上层重试）。
     */
    private EmResponse emGet(String pathAndQuery, String referer) throws IOException, InterruptedException {
        IOException last = null;
        for (String host : EASTMONEY_HOSTS) {
            try {
                EmRateLimiter.INSTANCE.acquire();
                var req = HttpRequest.newBuilder().uri(URI.create(host + pathAndQuery))
                    .timeout(Duration.ofSeconds(8))
                    .header("User-Agent", DataUtils.UA)
                    .header("Referer", referer)
                    .GET().build();
                var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
                return new EmResponse(resp.statusCode(), resp.body());
            } catch (IOException e) {
                last = e;
                LOG.debug("SignalDataClient: host {} failed: {}", host, e.getMessage());
            }
        }
        throw last;
    }

    private final com.jujin.harness.market.http.AgentHttpClient http;

    @Inject
    public SignalDataClient(com.jujin.harness.market.http.AgentHttpClient http) {
        this.http = http;
    }

    // ═══════════════════════════════════════════════════════════════
    // Dragon Tiger Board (龙虎榜)
    // ═══════════════════════════════════════════════════════════════

    public record LhbEntry(String date, String reason, String buySeats, String sellSeats,
                           BigDecimal buyAmount, BigDecimal sellAmount, BigDecimal netAmount) {}

    /**
     * Fetch dragon-tiger board appearances for a stock.
     * @param code 6-digit A-stock code
     * @param lookBackDays how many days back to search (default 30)
     */
    public List<LhbEntry> fetchDragonTigerBoard(String code, int lookBackDays)
        throws IOException, InterruptedException {
        String secid = code.startsWith("6") ? "1." + code : "0." + code;
        var resp = emGet("/api/qt/stock/lhb/his/get"
            + "?secid=" + secid
            + "&fields1=f1,f2,f3,f4,f5,f6,f7,f8,f9,f10,f11,f12,f13"
            + "&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61,f62,f63,f64,f65,f66,f67"
            + "&page=1&pagesize=" + Math.min(lookBackDays, 60),
            "https://data.eastmoney.com/");
        if (resp.status() != 200) return List.of();
        return parseLhb(JsonUtils.parseObject(resp.body()));
    }

    private List<LhbEntry> parseLhb(JsonObject root) {
        JsonObject data = root != null ? root.getObject("data") : null;
        if (data == null) return List.of();
        JsonArray klines = data.getArray("klines");
        if (klines == null || klines.size() == 0) return List.of();
        List<LhbEntry> entries = new ArrayList<>();
        for (int i = 0; i < Math.min(klines.size(), 20); i++) {
            String line = klines.getString(i);
            if (line == null) continue;
            String[] f = line.split(",");
            if (f.length < 8) continue;
            entries.add(new LhbEntry(f[0], f[1], f[2], f[3],
                DataUtils.bd(f[4]), DataUtils.bd(f[5]), DataUtils.bd(f[6])));
        }
        return entries;
    }

    // ═══════════════════════════════════════════════════════════════
    // Consensus EPS (分析师一致预期)
    // ═══════════════════════════════════════════════════════════════

    public record ConsensusEps(int analystCount, BigDecimal epsAvg, BigDecimal epsHigh,
                               BigDecimal epsLow, BigDecimal forwardPE, BigDecimal peg,
                               String fiscalYear) {}

    public List<ConsensusEps> fetchConsensus(String code) throws IOException, InterruptedException {
        String marketCode = code.startsWith("6") ? "SH" + code : "SZ" + code;
        String url = "https://datacenter-web.eastmoney.com/api/data/v1/get"
            + "?reportName=RPT_VALUEANALYSIS_DET"
            + "&columns=ALL"
            + "&filter=(SECURITY_CODE=\"" + marketCode + "\")"
            + "&pageNumber=1&pageSize=5"
            + "&sortColumns=TRADE_DATE&sortTypes=-1"
            + "&source=WEB&client=WEB";
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://data.eastmoney.com/").GET().build();
        EmRateLimiter.INSTANCE.acquire();
        var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) return List.of();
        return parseConsensus(JsonUtils.parseObject(resp.body()));
    }

    private List<ConsensusEps> parseConsensus(JsonObject root) {
        if (root == null) return List.of();
        JsonObject result = root.getObject("result");
        if (result == null) return List.of();
        JsonArray data = result.getArray("data");
        if (data == null) return List.of();
        List<ConsensusEps> items = new ArrayList<>();
        for (int i = 0; i < Math.min(data.size(), 3); i++) {
            JsonObject item = data.getObject(i);
            if (item == null) continue;
            BigDecimal eps = item.getBigDecimal("NET_PROFIT_FPS");
            BigDecimal pe = item.getBigDecimal("PE");
            BigDecimal peg = item.getBigDecimal("PEG");
            Integer count = item.getInt("RATING_ORG_NUM");
            items.add(new ConsensusEps(
                count != null ? count : 0,
                eps, null, null, pe, peg,
                item.getString("REPORT_DATE")));
        }
        return items;
    }

    // ═══════════════════════════════════════════════════════════════
    // Concept blocks (概念板块)
    // ═══════════════════════════════════════════════════════════════

    public record ConceptBlock(String name, BigDecimal changePct, int stockCount, String leadingStock) {}

    public List<ConceptBlock> fetchConceptBlocks(String code) throws IOException, InterruptedException {
        // 主源：东财 F10 核心题材（ssbk 所属板块）——2026-11-15 换源：
        // 旧的 /api/qt/slist/get 已停服（rc:102 无 data），F10 PageAjax 稳定可用
        try {
            var f10 = fetchConceptBlocksF10(code);
            if (!f10.isEmpty()) return f10;
        } catch (Exception e) {
            LOG.debug("F10 concept blocks failed for {}: {}", code, e.getMessage());
        }
        // 兜底：旧 slist 接口（保留以防 F10 变更；当前实测返回空）
        String secid = code.startsWith("6") ? "1." + code : "0." + code;
        var resp = emGet("/api/qt/slist/get"
            + "?secid=" + secid
            + "&spt=1&fltt=2&invt=2"
            + "&fields=f12,f14,f3,f104,f128",
            "https://quote.eastmoney.com/");
        if (resp.status() != 200) return List.of();
        return parseBlocks(JsonUtils.parseObject(resp.body()));
    }

    /**
     * 东财 F10 核心题材 — {@code ssbk}（所属板块）→ 概念块。
     *
     * <p>响应形状：{@code {"ssbk":[{"BOARD_CODE":"438","BOARD_NAME":"食品饮料",
     * "BOARD_RANK":1}, ...]}}。只取板块名与排名（涨跌幅/成分数/龙头该接口不提供，
     * 置 0/null——消费方 ConceptBlocksAdapter 只用 name）。
     */
    private List<ConceptBlock> fetchConceptBlocksF10(String code)
            throws IOException, InterruptedException {
        String market = code.startsWith("6") ? "SH" : "SZ";
        String url = "https://emweb.securities.eastmoney.com/PC_HSF10/CoreConception/PageAjax"
            + "?code=" + market + code;
        EmRateLimiter.INSTANCE.acquire();
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://emweb.securities.eastmoney.com/")
            .GET().build();
        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) return List.of();
        JsonObject root = JsonUtils.parseObject(resp.body());
        if (root == null) return List.of();
        JsonArray arr = root.getArray("ssbk");
        if (arr == null || arr.isEmpty()) return List.of();
        var out = new ArrayList<ConceptBlock>();
        for (int i = 0; i < Math.min(arr.size(), 12); i++) {
            var it = arr.getObject(i);
            if (it == null) continue;
            String name = it.getString("BOARD_NAME");
            if (name == null || name.isBlank()) continue;
            out.add(new ConceptBlock(name, BigDecimal.ZERO, 0, null));
        }
        return out;
    }

    private List<ConceptBlock> parseBlocks(JsonObject root) {
        if (root == null) return List.of();
        JsonObject data = root.getObject("data");
        if (data == null) return List.of();
        var diff = data.get("diff");
        if (diff == null) return List.of();
        JsonArray arr = diff instanceof JsonArray a ? a : null;
        if (arr == null) return List.of();
        List<ConceptBlock> blocks = new ArrayList<>();
        for (int i = 0; i < Math.min(arr.size(), 10); i++) {
            JsonObject item = arr.getObject(i);
            if (item == null) continue;
            blocks.add(new ConceptBlock(
                item.getString("f14"),
                BigDecimal.valueOf(
                    (item.getDouble("f3") != null ? item.getDouble("f3") : 0) / 100),
                item.getInt("f104") != null ? item.getInt("f104") : 0,
                item.getString("f128")));
        }
        return blocks;
    }

    // ═══════════════════════════════════════════════════════════════
    // Formatting for LLM context
    // ═══════════════════════════════════════════════════════════════

    public static String formatDragonTiger(List<LhbEntry> entries) {
        if (entries.isEmpty()) return "近30日无龙虎榜记录。";
        StringBuilder sb = new StringBuilder("龙虎榜 (最近" + entries.size() + "次上榜):\n");
        for (var e : entries) {
            sb.append("  ").append(e.date()).append(" | ").append(e.reason()).append("\n");
            sb.append("  买入席位: ").append(e.buySeats()).append("\n");
            sb.append("  卖出席位: ").append(e.sellSeats()).append("\n");
            sb.append("  净买额: ").append(e.netAmount()).append("万\n");
        }
        return sb.toString();
    }

    public static String formatConsensus(List<ConsensusEps> items) {
        if (items.isEmpty()) return "暂无分析师一致预期数据。";
        StringBuilder sb = new StringBuilder("分析师一致预期:\n");
        for (var e : items) {
            sb.append("  ").append(e.fiscalYear()).append(" | ")
              .append(e.analystCount()).append("家机构\n");
            if (e.epsAvg() != null) sb.append("  EPS: ").append(e.epsAvg()).append("\n");
            if (e.forwardPE() != null) sb.append("  PE: ").append(e.forwardPE()).append("\n");
            if (e.peg() != null) sb.append("  PEG: ").append(e.peg()).append("\n");
        }
        return sb.toString();
    }

    public static String formatBlocks(List<ConceptBlock> blocks) {
        if (blocks.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("所属概念板块:\n");
        for (var b : blocks) {
            sb.append("  ").append(b.name()).append(" ")
              .append("%+.2f%%".formatted(b.changePct())).append("\n");
        }
        return sb.toString();
    }
    // ═══════════════════════════════════════════════════════════════
    // Industry ranking (申万行业)
    // ═══════════════════════════════════════════════════════════════

    public record IndustryRank(String name, BigDecimal changePct, int stockCount, String leadingStock) {}

    public List<IndustryRank> fetchIndustryRanking() throws IOException, InterruptedException {
        var resp = emGet("/api/qt/clist/get"
            + "?pn=1&pz=10&po=1&np=1&fltt=2&invt=2&fid=f3&fs=m:90+t:2"
            + "&fields=f2,f3,f4,f12,f14,f15,f16,f17,f124,f128",
            "https://quote.eastmoney.com/");
        if (resp.status() != 200) return List.of();
        return parseIndustryRanking(JsonUtils.parseObject(resp.body()));
    }

    private List<IndustryRank> parseIndustryRanking(JsonObject root) {
        if (root == null) return List.of();
        JsonObject data = root.getObject("data");
        if (data == null) return List.of();
        var diff = data.get("diff");
        if (diff == null) return List.of();
        JsonArray arr = diff instanceof JsonArray a ? a : null;
        if (arr == null) return List.of();
        List<IndustryRank> ranks = new ArrayList<>();
        for (int i = 0; i < Math.min(arr.size(), 10); i++) {
            JsonObject item = arr.getObject(i);
            if (item == null) continue;
            Double f3 = item.getDouble("f3");
            ranks.add(new IndustryRank(item.getString("f14"),
                f3 != null ? BigDecimal.valueOf(f3 / 100) : BigDecimal.ZERO,
                item.getInt("f124") != null ? item.getInt("f124") : 0,
                item.getString("f128")));
        }
        return ranks;
    }

    public static String formatIndustryRanking(List<IndustryRank> ranks) {
        if (ranks.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("行业板块涨幅排名 (申万):\n");
        for (var r : ranks)
            sb.append("  ").append(r.name()).append(" ").append("%+.2f%%".formatted(r.changePct()))
              .append(" (").append(r.stockCount()).append("家, 龙头:").append(r.leadingStock()).append(")\n");
        return sb.toString();
    }
    // ═══════════════════════════════════════════════════════════════
    // Hot stocks (强势股)
    // ═══════════════════════════════════════════════════════════════

    public record HotStock(String code, String name, BigDecimal changePct, String reason) {}

    /** Fetch today's top gainers with reason tags. A-stock only. */
    public List<HotStock> fetchHotStocks() throws IOException, InterruptedException {
        var resp = emGet("/api/qt/clist/get"
            + "?pn=1&pz=10&po=1&np=1&fltt=2&invt=2&fid=f3&fs=m:0+t:6,m:0+t:80,m:1+t:2,m:1+t:23"
            + "&fields=f2,f3,f4,f12,f14,f15,f16,f17,f18",
            "https://quote.eastmoney.com/");
        if (resp.status() != 200) return List.of();
        return parseHotStocks(JsonUtils.parseObject(resp.body()));
    }

    private List<HotStock> parseHotStocks(JsonObject root) {
        if (root == null) return List.of();
        JsonObject data = root.getObject("data");
        if (data == null) return List.of();
        var diff = data.get("diff");
        if (diff == null) return List.of();
        JsonArray arr = diff instanceof JsonArray a ? a : null;
        if (arr == null) return List.of();
        List<HotStock> stocks = new ArrayList<>();
        for (int i = 0; i < Math.min(arr.size(), 10); i++) {
            JsonObject item = arr.getObject(i);
            if (item == null) continue;
            Double f3 = item.getDouble("f3");
            stocks.add(new HotStock(item.getString("f12"), item.getString("f14"),
                f3 != null ? BigDecimal.valueOf(f3 / 100) : BigDecimal.ZERO, ""));
        }
        return stocks;
    }

    public static String formatHotStocks(List<HotStock> stocks) {
        if (stocks.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("今日强势股 (涨幅榜):\n");
        for (var s : stocks)
            sb.append("  ").append(s.code()).append(" ").append(s.name()).append(" ")
              .append("%+.2f%%".formatted(s.changePct())).append("\n");
        return sb.toString();
    }

}
