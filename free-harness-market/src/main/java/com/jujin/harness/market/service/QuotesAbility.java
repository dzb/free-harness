package com.jujin.harness.market.service;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.market.GlobalQuote;
import com.jujin.harness.market.store.KlineStore;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.market.cache.SectorCache;
import com.jujin.harness.market.indicator.IndicatorService;
import com.jujin.harness.agent.tool.ToolDef;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 实时行情能力 — 报价 / 技术指标 / 板块热度 / 股票搜索。
 *
 * <p>只读面（全部 readOnly → autoAllow 缺省放行）。与 market-data（新闻/资金流/
 * 补数）的分工：这里管"现在怎么样"，那边管"最近发生了什么"。K 线原始明细
 * 故意不露——几百根 bar 塞给 LLM 是灾难，指标/摘要才是正确粒度。
 * 全市场筛选（/api/screen）也故意不露——5500 只快照在工具循环里太重。
 */
public final class QuotesAbility implements Ability {

    private final QuoteService quotes;
    private final KlineStore klineStore;
    private final StockInfoIndex stockIndex;
    private final SectorCache sectorCache;

    @com.jujin.freeway.ioc.annotation.Inject
    public QuotesAbility(QuoteService quotes, KlineStore klineStore,
                         StockInfoIndex stockIndex, SectorCache sectorCache) {
        this.quotes = quotes;
        this.klineStore = klineStore;
        this.stockIndex = stockIndex;
        this.sectorCache = sectorCache;
    }

    @Override public String id() { return "quotes"; }

    @Override public String title() { return "实时行情与指标"; }

    @Override public String whenToUse() {
        return "查实时报价（价格/PE/PB/涨跌幅）、技术指标（ma/macd/rsi/kdj/boll）、"
            + "热门板块、按名称找股票代码。涉及\"现在多少钱\"\"金叉了吗\"\"哪个板块热\"时用。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        var out = new java.util.ArrayList<ToolDef>();
        out.add(ToolDef.builder("check_data")
            .description("查询一只股票在本地数据库的数据覆盖情况：K线深度/最新日/因子窗口。"
                + "get_quote 或 get_indicator 报『无数据』时先用它确认，缺失时可建议用户触发采集。")
            .param("code", "6 位股票代码")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (klineStore == null) return "K线存储不可用";
                String c = code(args);
                if (c == null) return "code 参数缺失或非法";
                var last = klineStore.latestDate(c, com.jujin.harness.market.Market.CN, KlineStore.Period.DAILY);
                var earliest = klineStore.earliestDate(c, com.jujin.harness.market.Market.CN, KlineStore.Period.DAILY);
                long bars = klineStore.count(c, com.jujin.harness.market.Market.CN, KlineStore.Period.DAILY);
                var sb = new StringBuilder(c).append(" 本地数据覆盖:\n");
                sb.append("K线日线: ").append(bars).append(" 根");
                sb.append(earliest.isPresent() ? "（" + earliest.get() + " → " : "（");
                sb.append(last.isPresent() ? last.get() + "）" : "无）").append('\n');
                if (bars == 0)
                    sb.append("→ 本地无 K 线数据。可建议用户触发采集（/api/data/collect?code=").append(c).append("），或用 web_search 搜索近期行情。\n");
                else {
                    var lastDate = last.orElse(null);
                    if (lastDate != null && lastDate.isBefore(java.time.LocalDate.now().minusDays(
                        com.jujin.harness.market.service.DataRouter.KLINE_STALE_DAYS)))
                        sb.append("→ K线数据滞后（最新 ").append(lastDate).append("），可能需要补采。\n");
                }
                return sb.toString();
            })
            .build());
        out.add(ToolDef.builder("search_stock")
            .description("按名称/拼音/代码前缀搜索 A 股，返回代码与名称。"
                + "用户只说了股票名字时先用它换代码。")
            .param("query", "名称/拼音/代码片段")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (stockIndex == null) return "股票索引不可用";
                String q = args != null ? args.getString("query") : null;
                if (q == null || q.isBlank()) return "query 参数缺失";
                var results = stockIndex.search(q.strip(), 8);
                if (results.isEmpty()) return "无匹配股票: " + q;
                var sb = new StringBuilder();
                for (var id : results) sb.append(id.code()).append("  ").append(id.name()).append('\n');
                return sb.toString();
            })
            .build());
        out.add(ToolDef.builder("get_quote")
            .description("获取一只股票的实时报价：现价/涨跌幅/PE(TTM)/PB/52周高低/成交量额。")
            .param("code", "6 位股票代码（先用 search_stock 查询）")
            .readOnly().timeoutMs(15_000)
            .executor(args -> {
                if (quotes == null) return "行情服务不可用";
                String code = code(args);
                if (code == null) return "code 参数缺失或非法";
                GlobalQuote q = quotes.snapshot(code);
                if (q == null || q.curPrice() == null) return "无报价数据: " + code;
                var sb = new StringBuilder();
                sb.append(code);
                if (q.name() != null) sb.append(' ').append(q.name());
                sb.append("\n现价: ").append(q.curPrice());
                if (q.changePct() != null) sb.append("  涨跌幅: ").append(q.changePct()).append('%');
                if (q.peTtm() != null) sb.append("\nPE(TTM): ").append(q.peTtm());
                if (q.pe() != null) sb.append("  PB: ").append(q.pb());
                if (q.high52w() != null) sb.append("\n52周高: ").append(q.high52w())
                    .append("  52周低: ").append(q.low52w());
                if (q.amount() != null) sb.append("\n成交额: ").append(q.amount());
                return sb.toString();
            })
            .build());
        out.add(ToolDef.builder("get_indicator")
            .description("计算技术指标，返回最近数日数值。支持: ma(5/10/20/60), macd, rsi(14), kdj(9,3,3), boll(20,2)。")
            .param("code", "6 位股票代码")
            .param("name", "指标名: ma|macd|rsi|kdj|boll")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                if (klineStore == null) return "K线存储不可用";
                String code = code(args);
                String name = args != null ? args.getString("name") : null;
                if (code == null || name == null || name.isBlank())
                    return "code 与 name 参数均必需";
                var bars = klineStore.query(code,
                    LocalDate.now().minusDays(160), LocalDate.now(), KlineStore.ADJUST_QFQ);
                if (bars == null || bars.isEmpty())
                    return "无 K 线数据: " + code + "（可能尚未采集）";
                Object r = IndicatorService.compute(name.strip().toLowerCase(), bars);
                return "指标 " + name.toUpperCase() + " (" + code + " 最近 5 日):\n"
                    + tailRows(r, 5);
            })
            .build());
        out.add(ToolDef.builder("get_sector_hot")
            .description("查询热门板块（概念/行业），按热度排序返回 topN。")
            .param("type", "板块类型: concept(缺省)|industry", false)
            .param("top_n", "integer", false, "返回数量，缺省 8")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                if (sectorCache == null) return "板块数据不可用";
                String type = args != null && args.getString("type") != null
                    ? args.getString("type") : "concept";
                int topN = 8;
                if (args != null && args.get("top_n") instanceof Number n) topN = n.intValue();
                var data = sectorCache.query("eastmoney", type,
                    LocalDate.now().minusDays(30), LocalDate.now());
                var hot = SectorCache.findHottest(data, Math.max(1, Math.min(topN, 20)));
                if (hot.isEmpty()) return "无板块数据（今日可能未采集）";
                var sb = new StringBuilder("热门").append(
                    "industry".equals(type) ? "行业" : "概念").append("板块:\n");
                for (var h : hot) sb.append("- ").append(h.name()).append("\n");
                return sb.toString();
            })
            .build());
        return List.copyOf(out);
    }

    /** 6 位代码归一（容错：用户/LLM 可能传名称里夹的代码）。 */
    private static String code(JsonObject args) {
        if (args == null) return null;
        String c = args.getString("code");
        if (c == null) return null;
        String norm = com.jujin.harness.market.TickerNormalizer.normalize(c.trim(), com.jujin.harness.market.Market.CN);
        return norm.isEmpty() ? null : norm;
    }

    /** compute 返回 Map<String,Object>{name, data:List<row>} — 取尾部 n 行渲染。 */
    private static String tailRows(Object result, int n) {
        if (!(result instanceof Map<?, ?> m)) return String.valueOf(result);
        Object data = m.get("data");
        if (!(data instanceof List<?> list) || list.isEmpty()) return String.valueOf(result);
        int from = Math.max(0, list.size() - n);
        var sb = new StringBuilder();
        for (int i = from; i < list.size(); i++) sb.append(list.get(i)).append('\n');
        return sb.toString();
    }
}
