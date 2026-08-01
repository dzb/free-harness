package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * A-stock signal data: Dragon Tiger Board, consensus EPS, concept blocks.
 * All from East Money free APIs — zero auth required.
 */
public final class SignalDataClient {

    private final HttpGateway http;

    @Inject
    public SignalDataClient(HttpGateway http) {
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
        String url = "https://push2.eastmoney.com/api/qt/stock/lhb/his/get"
            + "?secid=" + secid
            + "&fields1=f1,f2,f3,f4,f5,f6,f7,f8,f9,f10,f11,f12,f13"
            + "&fields2=f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61,f62,f63,f64,f65,f66,f67"
            + "&page=1&pagesize=" + Math.min(lookBackDays, 60);
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://data.eastmoney.com/").GET().build();
        EmRateLimiter.INSTANCE.acquire();
        var resp = http.send(req);
        if (resp.statusCode() != 200) return List.of();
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
        var resp = http.send(req);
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
        String secid = code.startsWith("6") ? "1." + code : "0." + code;
        String url = "https://push2.eastmoney.com/api/qt/slist/get"
            + "?secid=" + secid
            + "&spt=1&fltt=2&invt=2"
            + "&fields=f12,f14,f3,f104,f128";
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://quote.eastmoney.com/").GET().build();
        EmRateLimiter.INSTANCE.acquire();
        var resp = http.send(req);
        if (resp.statusCode() != 200) return List.of();
        return parseBlocks(JsonUtils.parseObject(resp.body()));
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
              .append(String.format("%+.2f%%", b.changePct())).append("\n");
        }
        return sb.toString();
    }
    // ═══════════════════════════════════════════════════════════════
    // Industry ranking (申万行业)
    // ═══════════════════════════════════════════════════════════════

    public record IndustryRank(String name, BigDecimal changePct, int stockCount, String leadingStock) {}

    public List<IndustryRank> fetchIndustryRanking() throws IOException, InterruptedException {
        String url = "https://push2.eastmoney.com/api/qt/clist/get"
            + "?pn=1&pz=10&po=1&np=1&fltt=2&invt=2&fid=f3&fs=m:90+t:2"
            + "&fields=f2,f3,f4,f12,f14,f15,f16,f17,f124,f128";
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA).header("Referer", "https://quote.eastmoney.com/").GET().build();
            EmRateLimiter.INSTANCE.acquire();
        var resp = http.send(req);
        if (resp.statusCode() != 200) return List.of();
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
            sb.append("  ").append(r.name()).append(" ").append(String.format("%+.2f%%", r.changePct()))
              .append(" (").append(r.stockCount()).append("家, 龙头:").append(r.leadingStock()).append(")\n");
        return sb.toString();
    }
    // ═══════════════════════════════════════════════════════════════
    // Hot stocks (强势股)
    // ═══════════════════════════════════════════════════════════════

    public record HotStock(String code, String name, BigDecimal changePct, String reason) {}

    /** Fetch today's top gainers with reason tags. A-stock only. */
    public List<HotStock> fetchHotStocks() throws IOException, InterruptedException {
        String url = "https://push2.eastmoney.com/api/qt/clist/get"
            + "?pn=1&pz=10&po=1&np=1&fltt=2&invt=2&fid=f3&fs=m:0+t:6,m:0+t:80,m:1+t:2,m:1+t:23"
            + "&fields=f2,f3,f4,f12,f14,f15,f16,f17,f18";
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
                .header("User-Agent", DataUtils.UA).header("Referer", "https://quote.eastmoney.com/").GET().build();
            EmRateLimiter.INSTANCE.acquire();
        var resp = http.send(req);
        if (resp.statusCode() != 200) return List.of();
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
              .append(String.format("%+.2f%%", s.changePct())).append("\n");
        return sb.toString();
    }

    // ═══════════════════════════════════════════════════════════════
    // 同花顺热点 — 全市场强势股+题材归因（zx.10jqka.com.cn, 零鉴权）
    // ═══════════════════════════════════════════════════════════════

    public record ThsHotStock(String code, String name, String reason,
                               BigDecimal price, BigDecimal changePct,
                               BigDecimal turnoverPct, BigDecimal ddeNetFlow) {}

    /** 当日全市场强势股+题材归因。零鉴权，~125 只。 */
    public List<ThsHotStock> fetchThsHotStocks() throws IOException, InterruptedException {
        String date = LocalDate.now().toString();
        String url = "http://zx.10jqka.com.cn/event/api/getharden/"
            + "date/" + date + "/orderby/date/orderway/desc/charset/GBK/";
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/117.0.0.0 Safari/537.36")
            .GET().build();
        var resp = http.send(req);
        if (resp.statusCode() != 200) return List.of();
        return parseThsHot(JsonUtils.parseObject(resp.body()));
    }

    private List<ThsHotStock> parseThsHot(JsonObject root) {
        if (root == null) return List.of();
        var data = root.get("data");
        if (data == null || !(data instanceof com.jujin.freeway.commons.json.JsonArray arr)) return List.of();
        var stocks = new ArrayList<ThsHotStock>();
        for (int i = 0; i < arr.size(); i++) {
            var item = arr.getObject(i);
            if (item == null) continue;
            stocks.add(new ThsHotStock(
                item.getString("code"), item.getString("name"), item.getString("reason"),
                bd(item.getDouble("close")), bd(item.getDouble("zhangfu")),
                bd(item.getDouble("huanshou")), bd(item.getDouble("ddejingliang"))));
        }
        return stocks;
    }

    // ═══════════════════════════════════════════════════════════════
    // 板块资金流向四档（push2 clist 补资金流字段）
    // ═══════════════════════════════════════════════════════════════

    public record BoardFundFlow(String name, BigDecimal changePct, BigDecimal mainFlow,
                                 BigDecimal superLargeFlow, BigDecimal largeFlow,
                                 BigDecimal mediumFlow, BigDecimal smallFlow) {}

    /**
     * 行业板块资金流向（按主力净流入降序）。
     * fields f3=涨跌幅, f62=主力净流入, f184=主力净占比, f66=超大单净流入,
     *       f69=大单净流入, f72=中单净流入, f75=小单净流入
     */
    public List<BoardFundFlow> fetchBoardFundFlow() throws IOException, InterruptedException {
        String url = "https://push2.eastmoney.com/api/qt/clist/get"
            + "?pn=1&pz=100&po=1&np=1&fltt=2&invt=2&fid=f62&fs=m:90+t:2"
            + "&fields=f3,f14,f62,f184,f66,f69,f72,f75";
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://data.eastmoney.com/").GET().build();
        EmRateLimiter.INSTANCE.acquire();
        var resp = http.send(req);
        if (resp.statusCode() != 200) return List.of();
        return parseBoardFundFlow(JsonUtils.parseObject(resp.body()));
    }

    private List<BoardFundFlow> parseBoardFundFlow(JsonObject root) {
        if (root == null) return List.of();
        JsonObject data = root.getObject("data");
        if (data == null) return List.of();
        var diff = data.get("diff");
        if (diff == null || !(diff instanceof com.jujin.freeway.commons.json.JsonArray arr)) return List.of();
        var flows = new ArrayList<BoardFundFlow>();
        for (int i = 0; i < arr.size(); i++) {
            var item = arr.getObject(i);
            if (item == null) continue;
            flows.add(new BoardFundFlow(
                item.getString("f14"),
                bd(item.getDouble("f3")), bd(item.getDouble("f62")),
                bd(item.getDouble("f66")), bd(item.getDouble("f69")),
                bd(item.getDouble("f72")), bd(item.getDouble("f75"))));
        }
        return flows;
    }

    // ═══════════════════════════════════════════════════════════════
    // 打板四池（push2ex，走 em_get 限流）
    // ═══════════════════════════════════════════════════════════════

    public record LimitPoolEntry(String code, String name, BigDecimal price, BigDecimal changePct,
                                  int limitUpDays, BigDecimal turnoverPct, String industry) {}

    /** 涨停池 — 当日涨停股（按封板时间排序）。 */
    public List<LimitPoolEntry> fetchZtPool() throws IOException, InterruptedException {
        return fetchLimitPool("getTopicZTPool", "fbt:asc", "").stream()
            .filter(e -> e.limitUpDays() > 0).toList();
    }

    /** 炸板池 — 涨停后开板的股票。 */
    public List<LimitPoolEntry> fetchZbPool() throws IOException, InterruptedException {
        return fetchLimitPool("getTopicZBPool", "open_time:asc", "");
    }

    /** 跌停池 — 当日跌停股。 */
    public List<LimitPoolEntry> fetchDtPool() throws IOException, InterruptedException {
        return fetchLimitPool("getTopicDTPool", "fbt:asc", "");
    }

    /** 昨涨停池 — 昨日涨停股今日表现（算晋级率/赚钱效应）。 */
    public List<LimitPoolEntry> fetchYesterdayZtPool() throws IOException, InterruptedException {
        String yesterday = java.time.LocalDate.now().minusDays(1).format(
            java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd"));
        return fetchLimitPool("getYesterdayZTPool", "fbt:asc", "&Date=" + yesterday);
    }

    private List<LimitPoolEntry> fetchLimitPool(String endpoint, String sort, String extraParams)
            throws IOException, InterruptedException {
        String url = "https://push2ex.eastmoney.com/" + endpoint
            + "?ut=7eea3edcaed734bece9c18e286b00ff4"
            + "&UserIndex=0&page=1&pageSize=50&Sort=" + sort
            + "&FBT=10&node=hs_a&_=" + System.currentTimeMillis()
            + extraParams;
        var req = HttpRequest.newBuilder().uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://quote.eastmoney.com/").GET().build();
        EmRateLimiter.INSTANCE.acquire();
        var resp = http.send(req);
        if (resp.statusCode() != 200) return List.of();
        return parseLimitPool(JsonUtils.parseObject(resp.body()));
    }

    private List<LimitPoolEntry> parseLimitPool(JsonObject root) {
        if (root == null) return List.of();
        JsonObject data = root.getObject("Data");
        if (data == null) return List.of();
        var pool = data.get("pool");
        if (pool == null || !(pool instanceof com.jujin.freeway.commons.json.JsonArray arr)) return List.of();
        var entries = new ArrayList<LimitPoolEntry>();
        for (int i = 0; i < arr.size(); i++) {
            var item = arr.getObject(i);
            if (item == null) continue;
            entries.add(new LimitPoolEntry(
                item.getString("c"), item.getString("n"),
                bd(item.getDouble("p")), bd(item.getDouble("zdf") / 100),
                item.getInt("lbc") != null ? item.getInt("lbc") : 0,
                bd(item.getDouble("hs")), item.getString("hybk")));
        }
        return entries;
    }

    private static BigDecimal bd(Double v) { return v != null ? BigDecimal.valueOf(v) : BigDecimal.ZERO; }
}
