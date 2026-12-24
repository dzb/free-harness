package com.jujin.harness.market.ability;

import com.jujin.harness.market.Market;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.market.model.DataItem;
import com.jujin.harness.market.model.DataTopic;
import com.jujin.harness.market.client.FundFlowClient;
import com.jujin.harness.market.client.NewsClient;
import com.jujin.harness.market.client.SignalDataClient;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.CorporateEventStore;
import com.jujin.harness.market.store.KLineStore;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import com.jujin.harness.market.model.DataRequest;
import com.jujin.harness.market.store.DataFetchSnapshot;
import com.jujin.harness.market.store.CachedDataReader;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.agent.tool.ToolReply;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 行情数据能力 — 原驻 ResearchManager.CORE_TOOLS 的三个研究工具迁入能力池
 *
 * <p>运行绑定（{@link Bindings}）：
 * <ul>
 *   <li>{@code code} — 股票代码（get_fund_flow 的缺省参数/上下文）</li>
 *   <li>{@code market} — {@link Market}</li>
 *   <li>{@code session} — {@link DataFetchSnapshot}（deepen_data 的按需补数）</li>
 * </ul>
 * 缺绑定的工具从面里剔除（如无 session 时不露 deepen_data）。{@code get_fund_flow} 例外：
 * 始终注册，{@code code} 可显式给，缺省才回落到绑定值（与 {@code get_quote} 一致）。
 */
public final class MarketDataAbility implements Ability {

    private final NewsClient newsClient;
    /** 资金流取数口——{@link FundFlowClient} 是 final，抽接口便于单测注入假数据。 */
    final FundFlowSource fundFlow;
    private final CachedDataReader store;

    /** 复权因子摘要取数口（单测注入）。 */
    interface FactorSource {
        Optional<Map<String, Object>> summary(String code);
    }
    private FactorSource factorSource;

    /** 龙虎榜/异动取数口（live 源；单测注入）。 */
    interface SignalSource {
        String dragonTiger(String code, int days) throws Exception;
    }
    private SignalSource signalSource;

    /** 资金流取数口（生产实现直接委托 {@link FundFlowClient}）。 */
    interface FundFlowSource {
        FundFlowClient.FundFlowData fetch(String code) throws Exception;
        java.math.BigDecimal fetchNorthboundNet() throws Exception;
    }

    @com.jujin.freeway.ioc.annotation.Inject
    public MarketDataAbility(NewsClient newsClient, FundFlowClient fundFlowClient,
                             CachedDataReader store,
                             KLineStore klineStore, AdjustmentFactorStore factorStore,
                             CorporateEventStore eventStore, SignalDataClient signalClient) {
        this.newsClient = newsClient;
        this.fundFlow = new FundFlowSource() {
            @Override public FundFlowClient.FundFlowData fetch(String code) {
                return fundFlowClient.fetch(code);
            }
            @Override public java.math.BigDecimal fetchNorthboundNet() throws Exception {
                return fundFlowClient.fetchNorthboundNet();
            }
        };
        this.store = store;
        this.signalSource = signalClient == null ? null : (code, days) -> {
            var entries = signalClient.fetchDragonTigerBoard(code, days);
            return SignalDataClient.formatDragonTiger(entries);
        };
        this.factorSource = code -> {
            var out = new LinkedHashMap<String, Object>();
            out.put("code", code);
            var cov = klineStore != null
                ? klineStore.coverageRow(code, Market.CN, KLineStore.Period.DAILY,
                    KLineStore.ADJUST_NONE)
                : Optional.<KLineStore.CoverageRow>empty();
            cov.ifPresent(c -> {
                out.put("factorVersion", c.factorVersion());
                out.put("factorFrom", c.factorFirstDate() != null ? c.factorFirstDate().toString() : null);
                out.put("factorTo", c.factorLastDate() != null ? c.factorLastDate().toString() : null);
                out.put("priceFrom", c.firstDate() != null ? c.firstDate().toString() : null);
                out.put("priceTo", c.lastDate() != null ? c.lastDate().toString() : null);
                boolean gap = c.factorFirstDate() != null && c.firstDate() != null
                    && c.factorFirstDate().isAfter(c.firstDate());
                out.put("factorGap", gap);
            });
            out.put("factorCount", factorStore != null ? factorStore.count(code, Market.CN) : 0);
            out.put("events", eventStore != null ? eventStore.events(code, Market.CN).size() : 0);
            return Optional.of(out);
        };
    }

    /** 兼容构造（无因子取数口：audit_price_factors 报无覆盖；单测/旧装配）。 */
    public MarketDataAbility(NewsClient newsClient, FundFlowClient fundFlowClient,
                             CachedDataReader store) {
        this(newsClient, fundFlowClient, store, null, null, null, null);
    }

    /** 单测工厂：注入因子摘要取数口。 */
    static MarketDataAbility withFactorSource(FactorSource source) {
        var a = new MarketDataAbility(null, (FundFlowSource) null, null);
        a.factorSource = source;
        return a;
    }

    /** 单测工厂：注入龙虎榜取数口。 */
    static MarketDataAbility withSignalSource(SignalSource source) {
        var a = new MarketDataAbility(null, (FundFlowSource) null, null);
        a.signalSource = source;
        return a;
    }

    /** 单测用：注入假取数口（news/store 缺席即可，本类只在对应工具被调时才用到它们）。 */
    static MarketDataAbility withFundFlowSource(FundFlowSource source) {
        return new MarketDataAbility(null, source, null);
    }

    private MarketDataAbility(NewsClient newsClient, FundFlowSource source,
                              CachedDataReader store) {
        this.newsClient = newsClient;
        this.fundFlow = source;
        this.store = store;
        this.factorSource = null;
    }

    @Override public String id() { return "market-data"; }

    /** refresh_data 只读重取当前会话的数据快照；HEAVY 仅负责限流。 */
    @Override public boolean autoAllowHeavy(String toolName, boolean readOnly) {
        return "refresh_data".equals(toolName);
    }

    @Override public String title() { return "行情与基本面数据"; }

    @Override public String whenToUse() {
        return "内置行情/基本面数据源：搜索财经新闻验证场景与因果链、获取 A 股资金流、"
            + "以更严格的新鲜度补拉某类数据（分析师报告疑似过时或关键论断需要最新数据时）。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        String code = run.get("code", String.class);
        Market market = run.get("market", Market.class);
        DataFetchSnapshot session = run.get("session", DataFetchSnapshot.class);

        var out = new java.util.ArrayList<ToolDef>();
        out.add(ToolDef.builder("search_news").network()
            .description("检索财经新闻（按关键词）：核验事件与因果链；返回标题/来源/日期/摘要，"
                + "并带 source/asOf/degraded 口径。")
            .param("query", "检索关键词（公司名/事件/主题）")
            .readOnly()
            .executor(args -> {
                var articles = newsClient.search(args.getString("query"),
                    market != null ? market : Market.CN);
                long newsStart = System.nanoTime();
                // 新闻走 searchapi/so（第三套 WAF），与 push2 分开登记：push2 被封不等于新闻不可用
                com.jujin.harness.market.health.SourceHealth.record("eastmoney-news", "news",
                    articles != null, (System.nanoTime() - newsStart) / 1_000_000L,
                    articles == null ? "null" : null);
                String body = NewsClient.formatArticles(articles);
                // 三件套：新闻源 / 最新条目日期 / 是否落后（>7 天）或空结果
                java.time.LocalDate newest = null;
                if (articles != null) {
                    for (var a : articles) {
                        if (a.date() != null && (newest == null || a.date().isAfter(newest))) {
                            newest = a.date();
                        }
                    }
                }
                var today = com.jujin.harness.market.TimeUtils.nowCn();
                var meta = (articles == null || articles.isEmpty())
                    ? new com.jujin.harness.market.health.SourceMeta.Meta("eastmoney", newest != null ? newest.toString() : null, true,
                        java.util.List.of("无新闻结果（源端为空或查询无命中）"))
                    : com.jujin.harness.market.health.SourceMeta.ofNews("eastmoney", newest, today,
                        com.jujin.harness.market.health.SourceHealth.cooldownMsOf("eastmoney"));
                String text = body + "\n" + meta.line();
                return meta.degraded()
                    ? ToolReply.degraded(text, String.join("；", meta.reasons()))
                    : ToolReply.ok(text);
            })
            .build());
        // 始终注册：普通对话问「茅台最近资金流怎么样」时也要能用（code 可显式给，
        // 缺省取本轮绑定的代码——与 get_quote 的行为一致）。
        out.add(ToolDef.builder("get_fund_flow")
            .description("获取 A 股个股主力资金流；返回带 source/asOf/degraded。"
                + "北向每日净流入自 2024-08-19 起停止披露——市场北向成交额请用 get_northbound，"
                + "两融余额/融资净买入请用 get_margin_data。")
            .param("code", "string", false, "6 位股票代码（缺省用本轮对话绑定的股票）")
            .readOnly()
            .executor(args -> {
                if (market != null && market != Market.CN) {
                    return "Fund flow data only available for A-shares";
                }
                // 显式参数优先（与 get_quote 一致），缺省回落到本轮绑定代码。
                String raw = args != null ? args.getString("code") : null;
                String target = raw != null ? com.jujin.harness.market.DataUtils.codeArg(args) : null;
                if (raw != null && target == null) return "非法股票代码: " + raw;
                if (target == null && code != null && !code.isBlank()) {
                    target = com.jujin.harness.market.TickerNormalizer.normalize(
                        code.strip(), Market.CN);
                }
                if (target == null || target.isBlank()) {
                    return "请给出 6 位股票代码（例如 600519）";
                }
                var ff = fundFlow.fetch(target);
                var nb = fundFlow.fetchNorthboundNet();
                // 措辞避开「不可用」：AgentRunner.classifyOutcome 会把含这三字的成功结果记成失败
                if (ff == null) {
                    return ToolReply.degraded("资金流向：源端暂无该码数据（" + target
                        + "，可能停牌或未被源收录）\n" + fundFlowMetaLine(null), "无资金流数据");
                }
                String body = FundFlowClient.format(ff, nb);
                var meta = fundFlowMeta(ff);
                String text = body + "\n" + meta.line();
                return meta.degraded()
                    ? ToolReply.degraded(text, String.join("；", meta.reasons()))
                    : ToolReply.ok(text);
            })
            .build());
        out.add(ToolDef.builder("audit_price_factors")
            .description("**解释「为什么价格口径不一致 / 复权因子对不对」时用**（只读）："
                + "该码复权因子版本、覆盖区间、因子起点是否晚于行情起点（=缺口）、事件数与因子行数。")
            .param("code", "6 位股票代码")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                String c = com.jujin.harness.market.DataUtils.codeArg(args);
                if (c == null) return "code 参数缺失或非法";
                var sum = factorSource != null ? factorSource.summary(c) : Optional.<Map<String, Object>>empty();
                if (sum.isEmpty()) return "该码没有因子覆盖记录: " + c;
                return com.jujin.freeway.commons.json.JsonUtils.toJson(sum.get());
            })
            .build());
        out.add(ToolDef.builder("get_signals")
            .description("**查龙虎榜/异动信号时用**（只读，A 股）：最近 N 个交易日的上榜记录与买卖席位。"
                + "来自东财信号源（实时请求，受限流约束）；为空时如实说明。")
            .param("code", "6 位股票代码")
            .param("days", "integer", false, "回看交易日（默认 10，范围 5–30）")
            .readOnly().timeoutMs(25_000)
            .executor(args -> {
                String c = com.jujin.harness.market.DataUtils.codeArg(args);
                if (c == null) return ToolReply.error("code 参数缺失或非法");
                if (signalSource == null) return ToolReply.error("信号源未接入");
                int days = 10;
                Integer raw = args != null ? args.getInt("days") : null;
                if (raw != null) days = Math.max(5, Math.min(30, raw));
                try {
                    return ToolReply.ok(signalSource.dragonTiger(c, days));
                } catch (Exception e) {
                    return ToolReply.error("龙虎榜取数失败: "
                        + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
                }
            })
            .build());
        if (session != null) {
            out.add(ToolDef.builder("refresh_data").heavy()
                .description("按更严格的新鲜度重新拉取某一类数据（FINANCIALS/NEWS/SENTIMENT/FUND_FLOW/SIGNALS），"
                    + "仅在分析师报告明显过时或关键结论需要最新数据时使用。")
                .param("topic", "要刷新的话题：FINANCIALS|NEWS|SENTIMENT|FUND_FLOW|SIGNALS")
                .readOnly()
                .executor(args -> runDeepenData(args.getString("topic"), session))
                .build());
        }
        return List.copyOf(out);
    }

    /**
     * 资金流三件套（纯函数，可测）：source / asOf（数据日）/ 是否滞后（>2 天）或空结果。
     */
    static com.jujin.harness.market.health.SourceMeta.Meta fundFlowMeta(
            FundFlowClient.FundFlowData ff) {
        var today = com.jujin.harness.market.TimeUtils.nowCn();
        if (ff == null) {
            return new com.jujin.harness.market.health.SourceMeta.Meta("eastmoney", null, true,
                java.util.List.of("无资金流数据"));
        }
        var asOf = com.jujin.harness.market.health.SourceMeta.dateOf(ff.date());
        String served = ff.source() != null && !ff.source().isBlank() ? ff.source() : "eastmoney";
        return com.jujin.harness.market.health.SourceMeta.ofFundFlow(served, asOf, today,
            com.jujin.harness.market.health.SourceHealth.cooldownMsOf("eastmoney"));
    }

    static String fundFlowMetaLine(FundFlowClient.FundFlowData ff) {
        return fundFlowMeta(ff).line();
    }

    /** 原 ResearchManager.runDeepenData — 按需以 DAILY 新鲜度补拉某类数据。 */
    private String runDeepenData(String topicStr, DataFetchSnapshot session) {
        try {
            DataTopic topic = DataTopic.valueOf(topicStr.toUpperCase());
            var child = session.extend();
            var spec = DataRequest.of(topic, DataRequest.Freshness.DAILY);  // stricter than normal
            var items = store.query(child, spec);
            if (items.isEmpty()) return "[deepen_data] " + topicStr + ": 无新数据可用";
            return "[deepen_data] " + topicStr + " (最新数据, " + items.size() + " 条):\n"
                + items.stream().map(DataItem::toFormattedText)
                    .collect(Collectors.joining("\n"));
        } catch (IllegalArgumentException e) {
            return "Unknown topic: " + topicStr + ". Valid: FINANCIALS, NEWS, SENTIMENT, FUND_FLOW, SIGNALS";
        }
    }
}
