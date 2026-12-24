package com.jujin.harness.market.ability;
import com.jujin.harness.market.service.QuoteService;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.service.ValuationService;
import com.jujin.harness.market.service.SectorMembersService;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.market.StockQuote;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.market.IndexCode;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.store.IndexKLineStore;
import java.math.BigDecimal;
import java.math.RoundingMode;
import com.jujin.harness.market.health.SourceHealth;
import com.jujin.harness.market.health.SourceMeta;
import com.jujin.freeway.commons.json.JsonUtils;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.market.cache.SectorCache;
import com.jujin.harness.market.indicator.IndicatorService;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolErrorKind;
import com.jujin.harness.agent.tool.ToolReply;
import com.jujin.harness.market.DataUtils;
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
    private final KLineStore klineStore;
    private final StockInfoIndex stockIndex;
    private final SectorCache sectorCache;
    private final ValuationService valuation;
    private IndexSource indexSource;

    /** 指数行情取数口（单测注入；生产为 IndexKLineStore::query）。 */
    interface IndexSource { List<KLineBar> bars(String code, LocalDate from, LocalDate to); }

    /** 板块成分取数口（单测注入）。 */
    interface SectorMemberSource {
        List<SectorMembersService.Member> members(String sector, int limit) throws Exception;
    }
    private SectorMemberSource sectorMembers;

    /** 批量报价取数口（{@link QuoteService} 是 final，抽取数口便于单测注入）。 */
    interface BatchSource {
        Map<String, StockQuote> fetch(List<String> codes) throws Exception;
    }
    private BatchSource batchSource;

    @com.jujin.freeway.ioc.annotation.Inject
    public QuotesAbility(QuoteService quotes, KLineStore klineStore,
                         StockInfoIndex stockIndex, SectorCache sectorCache,
                         ValuationService valuation,
                         SectorMembersService sectorMembersService,
                         IndexKLineStore indexStore) {
        this.quotes = quotes;
        this.klineStore = klineStore;
        this.stockIndex = stockIndex;
        this.sectorCache = sectorCache;
        this.valuation = valuation;
        this.indexSource = indexStore == null ? null : indexStore::query;
        this.batchSource = quotes == null ? null : quotes::snapshotBatch;
        this.sectorMembers = sectorMembersService == null ? null
            : sectorMembersService::members;
    }

    /** 兼容构造（无指数存储；单测/旧装配）。 */
    public QuotesAbility(QuoteService quotes, KLineStore klineStore,
                         StockInfoIndex stockIndex, SectorCache sectorCache,
                         ValuationService valuation,
                         SectorMembersService sectorMembersService) {
        this(quotes, klineStore, stockIndex, sectorCache, valuation, sectorMembersService, null);
    }

    /** 兼容构造（无板块成分/指数存储；单测/旧装配）。 */
    public QuotesAbility(QuoteService quotes, KLineStore klineStore,
                         StockInfoIndex stockIndex, SectorCache sectorCache,
                         ValuationService valuation) {
        this(quotes, klineStore, stockIndex, sectorCache, valuation, null, null);
    }

    /** 单测工厂：注入板块成分取数口。 */
    static QuotesAbility withSectorMembers(SectorMemberSource source) {
        var a = new QuotesAbility(null, null, null, null, null, null);
        a.sectorMembers = source;
        return a;
    }

    /** 单测工厂：注入指数行情取数口。 */
    static QuotesAbility withIndexSource(IndexSource source) {
        var a = new QuotesAbility(null, null, null, null, null);
        a.indexSource = source;
        return a;
    }

    /** 单测工厂：注入批量报价取数口。 */
    static QuotesAbility withBatchSource(BatchSource source) {
        var a = new QuotesAbility(null, null, null, null, null);
        a.batchSource = source;
        return a;
    }

    /** 批量报价只数范围。 */
    static final int MIN_BATCH = 2;
    static final int MAX_BATCH = 20;

    private static String msg(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    @Override public String id() { return "quotes"; }

    /** 批量估值是只读分析（并发由 HEAVY 的 maxConcurrent 限流），不必逐次审批。 */
    @Override public boolean autoAllowHeavy(String toolName, boolean readOnly) {
        return "batch_valuations".equals(toolName);
    }

    @Override public String title() { return "实时行情与指标"; }

    @Override public String whenToUse() {
        return "查实时报价（价格/PE/PB/涨跌幅）、估值分位与股息率（get_valuation_history）、"
            + "技术指标（ma/macd/rsi/kdj/boll）、热门板块、按名称找股票代码。"
            + "涉及\"现在多少钱\"\"贵不贵\"\"金叉了吗\"\"哪个板块热\"时用。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        var out = new java.util.ArrayList<ToolDef>();
        out.add(batchQuotesTool());
        out.add(ToolDef.builder("lookup_stock")
            .description("按名称/拼音/代码前缀查找 A 股（名称→代码，不是内容检索），返回代码与名称。"
                + "用户只说了股票名字时先用它换代码。")
            .param("query", "名称/拼音/代码片段")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (stockIndex == null) return "股票索引不可用";
                String q = args != null ? args.getString("query") : null;
                if (q == null || q.isBlank()) return "query 参数缺失";
                var results = stockIndex.search(q.strip(), 8);
                if (results.isEmpty()) {
                    // 空结果也如实标（source/asOf/degraded），不含"不可用"三字
                    return "无匹配股票: " + q + "\nsource=local-index asOf=— degraded=true"
                        + "（本地股票索引无匹配）";
                }
                var sb = new StringBuilder();
                for (var id : results) sb.append(id.code()).append("  ").append(id.name()).append('\n');
                // 本地索引不是实时源：始终标注来源；无日期概念，asOf 记 —
                sb.append("source=local-index asOf=— degraded=false（本地股票索引，非实时行情）");
                return sb.toString();
            })
            .build());
        out.add(ToolDef.builder("get_quote")
            .description("获取一只股票的实时报价：现价/涨跌幅/PE(TTM)/PB/52周高低/成交量额。")
            .param("code", "6 位股票代码（先用 search_stock 查询）")
            .readOnly().timeoutMs(15_000)
            .executor(args -> {
                if (quotes == null) return ToolReply.error("行情服务不可用");
                String code = DataUtils.codeArg(args);
                if (code == null) return ToolReply.error("code 参数缺失或非法");
                StockQuote q = quotes.snapshot(code);
                if (q == null || q.curPrice() == null) return ToolReply.error("无报价数据: " + code);
                var sb = new StringBuilder();
                sb.append(code);
                if (q.name() != null) sb.append(' ').append(q.name());
                sb.append("\n现价: ").append(q.curPrice());
                if (q.changePct() != null) sb.append("  涨跌幅: ").append(q.changePct()).append('%');
                if (q.peTtm() != null) sb.append("\nPE(TTM): ").append(q.peTtm());
                if (q.pe() != null) sb.append("  PB: ").append(q.pb());
                if (q.dividendYield() != null) sb.append("\n股息率: ").append(q.dividendYield()).append('%');
                if (q.high52w() != null) sb.append("\n52周高: ").append(q.high52w())
                    .append("  52周低: ").append(q.low52w());
                if (q.amount() != null) sb.append("\n成交额: ").append(q.amount());
                if (q.source() != null) sb.append("\n源: ").append(q.source());
                // 三件套：实际服务源 / 数据新鲜度 / 是否降级（供 agent 如实转述）。
                // 停牌股腾讯也回当前时间 → 用成交量/成交额判断是否真有成交，无成交时
                // asOf 取本地 kline_daily 该码最后一根交易日（单码索引查询）。
                var asOf = asOfOf(q);
                var meta = com.jujin.harness.market.health.SourceMeta.of(q.source(), "tencent", asOf,
                    com.jujin.harness.market.TimeUtils.nowCn(),
                    com.jujin.harness.market.health.SourceHealth.cooldownMsOf(
                        q.source() != null ? q.source() : "tencent"));
                sb.append('\n').append(meta.line());
                String text = sb.toString();
                return meta.degraded()
                    ? ToolReply.degraded(text, String.join("；", meta.reasons()))
                    : ToolReply.ok(text);
            })
            .build());
        out.add(ToolDef.builder("batch_valuations").heavy()
            .description("**用户要在多只候选股之间比较贵不贵时用这个**（2–20 只，不要循环 get_valuation_history）。"
                + "一次返回每只 PE(TTM)/PB 的当前值与近 N 年分位、股息率、样本点与数据说明；"
                + "用于低估值/价值/逆向/估值分位/股息率筛选后的核实。")
            .param("codes", "string[]，2–20 个 6 位代码（也接受逗号分隔字符串）")
            .param("years", "回看年数，缺省 5", false)
            .readOnly().timeoutMs(60_000)
            .executor(args -> {
                if (valuation == null) return "估值服务不可用";
                var codes = parseCodes(args);
                if (codes.size() < 2 || codes.size() > MAX_BATCH) {
                    return "需要 2–20 只股票，当前 " + codes.size()
                        + "。codes 请传数组，例如 [\"600519\",\"000858\"]";
                }
                int years = 5;
                if (args != null && args.get("years") instanceof Number n) years = Math.max(1, Math.min(10, n.intValue()));
                var vals = valuation.snapshotBatch(codes, years);
                var sb = new StringBuilder("批量估值（本地财报×前复权价，已校正送转）：\n");
                for (var v : vals) {
                    sb.append(v.code()).append("  PE=").append(v.peTtm())
                      .append("（分位 ").append(v.pePercentile() == null ? "—" : v.pePercentile() + "%").append("）")
                      .append("  PB=").append(v.pb())
                      .append("（分位 ").append(v.pbPercentile() == null ? "—" : v.pbPercentile() + "%").append("）")
                      .append("  股息率=").append(v.dividendYield() == null ? "—" : v.dividendYield() + "%")
                      .append("  samples=").append(v.samplePoints())
                      .append("  note=").append(v.note()).append('\n');
                }
                sb.append("source=local:fin_data+kline_daily; 价格源随单只回退；分位基于月末采样。");
                return sb.toString();
            })
            .build());
        out.add(ToolDef.builder("get_valuation_history")
            .description("获取估值证据：PE(TTM)与PB的当前值、近5年分位与区间，近12个月股息率。"
                + "价值/逆向风格判断安全边际、需要\"估值贵不贵\"证据时用本工具——"
                + "不要用新闻搜索或行情猜价格。分位基于本地财报×前复权价，已校正送转摊薄。")
            .param("code", "6 位股票代码（先用 search_stock 查询）")
            .param("years", "回看年数，缺省 5", false)
            .readOnly().timeoutMs(30_000)
            .executor(args -> {
                if (valuation == null) return "估值服务不可用";
                String code = DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                int years = 5;
                if (args != null && args.get("years") instanceof Number n)
                    years = Math.max(1, Math.min(10, n.intValue()));
                var v = valuation.snapshot(code, years);
                var sb = new StringBuilder(code);
                if (v.price() != null) {
                    sb.append("\n现价: ").append(v.price());
                    if (v.priceSource() != null) sb.append("（").append(v.priceSource()).append("）");
                } else {
                    sb.append("\n现价: 不可得（主备源均失败）");
                }
                if (v.peTtm() != null) {
                    sb.append("\nPE(TTM): ").append(v.peTtm());
                    if (v.pePercentile() != null)
                        sb.append("  近").append(years).append("年分位: ").append(v.pePercentile())
                            .append("%  区间: ").append(v.peRange()[0]).append(" ~ ").append(v.peRange()[1]);
                } else {
                    sb.append("\nPE(TTM): 不可得（财报序列缺失或亏损）");
                }
                if (v.pb() != null) {
                    sb.append("\nPB: ").append(v.pb());
                    if (v.pbPercentile() != null)
                        sb.append("  近").append(years).append("年分位: ").append(v.pbPercentile())
                            .append("%  区间: ").append(v.pbRange()[0]).append(" ~ ").append(v.pbRange()[1]);
                } else {
                    sb.append("\nPB: 不可得（BPS 缺失）");
                }
                if (v.dividendYield() != null)
                    sb.append("\n股息率(近12月): ").append(v.dividendYield())
                        .append("%（").append(v.dividendCount12m()).append(" 次分红）");
                else
                    sb.append("\n股息率(近12月): 无分红记录");
                if (v.note() != null) sb.append('\n').append(v.note());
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
                String code = DataUtils.codeArg(args);
                String name = args != null ? args.getString("name") : null;
                if (code == null || name == null || name.isBlank()) {
                    return ToolReply.error("code 与 name 参数均必需",
                        ToolErrorKind.MISSING_ARGUMENT);
                }
                java.util.List<KLineBar> bars;
                try {
                    bars = klineStore.query(code,
                        com.jujin.harness.market.TimeUtils.nowCn().minusDays(160),
                        com.jujin.harness.market.TimeUtils.nowCn(), KLineStore.ADJUST_QFQ);
                } catch (KLineStore.FactorCoverageException e) {
                    return "复权数据覆盖不足，无法计算指标: " + code + "（" + e.getMessage()
                        + "）；请先补复权因子后重试";
                }
                if (bars == null || bars.isEmpty())
                    return "无 K 线数据: " + code + "（可能尚未采集）";
                Object r = IndicatorService.compute(name.strip().toLowerCase(), bars);
                var lastBar = bars.get(bars.size() - 1).date();
                var meta = com.jujin.harness.market.health.SourceMeta.ofNews("local-db", lastBar,
                    com.jujin.harness.market.TimeUtils.nowCn(), 0);
                return "指标 " + name.toUpperCase() + " (" + code + " 最近 5 日):\n"
                    + tailRows(r, 5) + "\n" + meta.line();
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
                    com.jujin.harness.market.TimeUtils.nowCn().minusDays(30), com.jujin.harness.market.TimeUtils.nowCn());
                var hot = SectorCache.findHottest(data, Math.max(1, Math.min(topN, 20)));
                if (hot.isEmpty()) return "无板块数据（今日可能未采集）";
                var sb = new StringBuilder("热门").append(
                    "industry".equals(type) ? "行业" : "概念").append("板块:\n");
                for (var h : hot) sb.append("- ").append(h.name()).append("\n");
                return sb.toString();
            })
            .build());
        out.add(ToolDef.builder("get_sector_members")
            .description("**查某板块的成分股时用**（只读，A 股）：板块名（行业/概念，如 人工智能、半导体、白酒）"
                + "→ 成分股列表（代码/名称/现价/涨跌幅）。板块名需与东财一致；不确定板块名时先用 get_sector_hot 看热点板块。")
            .param("sector", "板块名称（如 人工智能、半导体、白酒）")
            .param("limit", "integer", false, "返回条数（默认 30，上限 100）")
            .readOnly().timeoutMs(25_000)
            .executor(args -> {
                String sector = args != null ? args.getString("sector") : null;
                if (sector == null || sector.isBlank()) return "sector 参数缺失（板块名称）";
                if (sectorMembers == null) return "板块成分服务未接入";
                int limit = 30;
                Integer raw = args != null ? args.getInt("limit") : null;
                if (raw != null) limit = Math.max(1, Math.min(100, raw));
                try {
                    var list = sectorMembers.members(sector.strip(), limit);
                    if (list == null || list.isEmpty()) {
                        return "未找到板块「" + sector + "」或成分股为空（板块名需与东财一致，可先用 get_sector_hot 查）";
                    }
                    var rows = new ArrayList<Map<String, Object>>();
                    for (var m : list) {
                        var row = new LinkedHashMap<String, Object>();
                        row.put("code", m.code());
                        row.put("name", m.name());
                        row.put("price", m.price());
                        row.put("changePct", m.changePct());
                        rows.add(row);
                    }
                    return JsonUtils.toJson(Map.of("sector", sector, "count", rows.size(), "members", rows));
                } catch (Exception e) {
                    return "板块成分取数失败: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                }
            })
            .build());
        out.add(indexQuoteTool());
        return List.copyOf(out);
    }

    /**
     * 指数行情 — 从 fundamentals 归位到 quotes：报价/估值是指数化行情域，
     * 数据源仍是独立 {@link IndexKLineStore}（指数与个股命名空间隔离）。
     */
    private ToolDef indexQuoteTool() {
        return ToolDef.builder("get_index_quote")
            .description("**查指数行情时用**（只读）：收/开/高/低、当日与近 5/20 日涨跌幅。"
                + "指数代码可用 000300/000905/000906/000001/399001 或带前缀 SH/SZ。")
            .param("code", "string", false, "指数代码（默认沪深300 = 000300）")
            .param("days", "integer", false, "回看交易日（默认 60，上限 250）")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                if (indexSource == null) return "指数行情存储未接入";
                String raw = args != null ? args.getString("code") : null;
                String code;
                try {
                    code = IndexCode.normalize(raw);
                } catch (Exception e) {
                    return e.getMessage();
                }
                int days = 60;
                Integer d = args != null ? args.getInt("days") : null;
                if (d != null) days = Math.max(5, Math.min(250, d));
                var to = com.jujin.harness.market.TimeUtils.nowCn();
                var bars = indexSource.bars(code, to.minusDays(days * 2L), to);
                if (bars == null || bars.isEmpty()) return "本地无该指数行情（先采集指数 K 线）";
                var last = bars.get(bars.size() - 1);
                var out = new LinkedHashMap<String, Object>();
                out.put("code", code);
                out.put("date", last.date().toString());
                out.put("close", toDouble(last.close()));
                out.put("open", toDouble(last.open()));
                out.put("high", toDouble(last.high()));
                out.put("low", toDouble(last.low()));
                out.put("changePct", pctChange(last.close(),
                    bars.size() > 1 ? bars.get(bars.size() - 2).close() : null));
                var b5 = indexAt(bars, 5);
                var b20 = indexAt(bars, 20);
                out.put("change5dPct", pctChange(last.close(), b5 != null ? b5.close() : null));
                out.put("change20dPct", pctChange(last.close(), b20 != null ? b20.close() : null));
                return JsonUtils.toJson(out);
            })
            .build();
    }

    private static KLineBar indexAt(List<KLineBar> bars, int back) {
        int i = bars.size() - 1 - back;
        return i >= 0 ? bars.get(i) : null;
    }

    /** 兼容模型常见的三种 codes 形态，去重并归一化。 */
    static List<String> parseCodes(JsonObject args) {
        var out = new ArrayList<String>();
        if (args == null) return out;
        Object raw = args.get("codes");
        if (raw instanceof com.jujin.freeway.commons.json.JsonArray arr) {
            addCodes(out, arr);
        } else if (raw != null) {
            String text = String.valueOf(raw).strip();
            // 模型有时把数组再序列化成字符串："[\"600519\",\"000858\"]"
            if (text.startsWith("[") || text.startsWith("{")) {
                try {
                    var arr = com.jujin.freeway.commons.json.JsonUtils.parseArray(text);
                    if (arr != null) {
                        addCodes(out, arr);
                    } else {
                        var obj = com.jujin.freeway.commons.json.JsonUtils.parseObject(text);
                        if (obj != null) {
                            var nested = obj.getArray("codes");
                            if (nested != null) {
                                addCodes(out, nested);
                            } else {
                                addCode(out, obj.getString("code"));
                                if (out.isEmpty()) addCode(out, obj.getString("symbol"));
                            }
                        }
                    }
                } catch (Exception ignored) {
                    for (String c : text.split("[,，;；\\s]+")) addCode(out, c);
                }
            } else {
                for (String c : text.split("[,，;；\\s]+")) addCode(out, c);
            }
        }
        if (out.isEmpty()) addCode(out, args.getString("code"));
        return out.stream().distinct().toList();
    }

    private static void addCodes(List<String> out,
                                 com.jujin.freeway.commons.json.JsonArray arr) {
        for (int i = 0; i < arr.size(); i++) {
            Object el = arr.get(i);
            String text;
            if (el instanceof JsonObject obj) {
                text = obj.getString("code");
                if (text == null) text = obj.getString("symbol");
            } else {
                text = el != null ? String.valueOf(el) : null;
            }
            addCode(out, text);
        }
    }

    private static void addCode(List<String> out, String text) {
        if (text == null || text.isBlank()) return;
        String norm = TickerNormalizer.normalize(text.trim(), Market.CN);
        if (!norm.isEmpty()) out.add(norm);
    }

    private static Double pctChange(BigDecimal now, BigDecimal before) {
        if (now == null || before == null || before.signum() == 0) return null;
        return now.subtract(before).divide(before, 6, RoundingMode.HALF_UP)
            .multiply(BigDecimal.valueOf(100)).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private static Double toDouble(BigDecimal v) { return v != null ? v.doubleValue() : null; }


    /** compute 返回 Map<String,Object>{name, data:List<row>} — 取尾部 n 行渲染。 */
    /**
     * 行情数据新鲜度：有成交 → 行情时间戳；无成交（停牌）→ 本地 K 线最后交易日。
     * 本地也查不到时退回行情时间戳（并在调用方由 SourceMeta 判定是否落后）。
     */
    java.time.LocalDate asOfOf(StockQuote q) {
        return asOfOf(q, code -> {
            if (klineStore == null) return java.util.Optional.<java.time.LocalDate>empty();
            return klineStore.latestDate(code, com.jujin.harness.market.Market.CN,
                com.jujin.harness.market.store.KLineStore.Period.DAILY);
        });
    }

    /** 纯逻辑（lastKlineDate 可注入，单测友好）。 */
    static java.time.LocalDate asOfOf(StockQuote q,
            java.util.function.Function<String, java.util.Optional<java.time.LocalDate>> lastKlineDate) {
        boolean noVolume = q.volume() <= 0 && (q.amount() == null || q.amount().signum() == 0);
        if (noVolume && lastKlineDate != null) {
            try {
                var last = lastKlineDate.apply(q.code());
                if (last != null && last.isPresent()) return last.get();
            } catch (Exception ignored) {
                // 查不到 → 退回时间戳
            }
        }
        return com.jujin.harness.market.health.SourceMeta.dateOf(q.timestamp());
    }

    private static String tailRows(Object result, int n) {
        if (!(result instanceof Map<?, ?> m)) return String.valueOf(result);
        Object data = m.get("data");
        if (!(data instanceof List<?> list) || list.isEmpty()) return String.valueOf(result);
        int from = Math.max(0, list.size() - n);
        var sb = new StringBuilder();
        for (int i = from; i < list.size(); i++) sb.append(list.get(i)).append('\n');
        return sb.toString();
    }

private ToolDef batchQuotesTool() {
        return ToolDef.builder("batch_quotes")
            .description("**用户一次问多只票的报价时用这个**（2–20 只；不要循环 get_quote）。"
                + "紧凑表格 code/name/price/changePct，逐只带 source/asOf/degraded。"
                + "codes 可传字符串数组、逗号分隔字符串，或 [{\"code\":\"600519\"}] 形式的对象数组。")
            .param("codes", "string[]，2–20 个 6 位代码；也接受逗号串或对象数组")
            .readOnly().timeoutMs(20_000)
            .executor(args -> {
                var codes = parseCodes(args);
                if (codes.size() < MIN_BATCH || codes.size() > MAX_BATCH) {
                    return "codes 需要 " + MIN_BATCH + "–" + MAX_BATCH + " 个合法代码（收到 " + codes.size() + "）";
                }
                Map<String, StockQuote> batch;
                try {
                    batch = batchSource != null ? batchSource.fetch(codes) : Map.of();
                } catch (Exception e) {
                    return "批量报价失败: " + msg(e);
                }
                var rows = new ArrayList<Map<String, Object>>();
                var today = com.jujin.harness.market.TimeUtils.nowCn();
                for (String code : codes) {
                    var q = batch.get(code);
                    var row = new LinkedHashMap<String, Object>();
                    row.put("code", code);
                    if (q == null || q.curPrice() == null) {
                        row.put("degraded", true);
                        row.put("degradedReason", "无报价数据");
                        rows.add(row);
                        continue;
                    }
                    row.put("name", q.name());
                    row.put("price", q.curPrice());
                    row.put("changePct", q.changePctComputed());
                    var asOf = SourceMeta.dateOf(q.timestamp());
                    row.put("source", q.source() != null ? q.source() : "unknown");
                    row.put("asOf", asOf != null ? asOf.toString() : null);
                    var meta = SourceMeta.of(q.source(), "tencent", asOf, today,
                        SourceHealth.cooldownMsOf(q.source() != null ? q.source() : "tencent"));
                    row.put("degraded", meta.degraded());
                    if (!meta.reasons().isEmpty()) {
                        row.put("degradedReason", String.join("；", meta.reasons()));
                    }
                    rows.add(row);
                }
                return JsonUtils.toJson(Map.of("count", rows.size(), "stocks", rows));
            })
            .build();
    }
}
