package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.client.MarginClient;
import com.jujin.harness.market.client.MarginClient.MarketPoint;
import com.jujin.harness.market.client.MarginClient.StockPoint;
import com.jujin.harness.market.client.NorthboundClient;
import com.jujin.harness.market.client.NorthboundClient.Snapshot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 市场资金面：两融余额与北向成交/活跃股。
 *
 * <p>两融是政策脉冲最直接的验证变量：融资余额是否连续增长、融资净买入是否转正。
 * 北向每日净流入自 2024-08-19 起停止披露，这里只提供成交额与活跃股，并明确标注
 * {@code netAvailable=false}，不把成交额冒充资金方向。
 *
 * <p>数据为交易所披露后的 T+1 汇总；市场级结果缓存 10 分钟，避免重复打接口。
 */
public final class MoneyFlowAbility implements Ability {

    interface MarginSource {
        List<MarketPoint> marketHistory(int limit) throws Exception;
        List<StockPoint> stockHistory(String code, int limit) throws Exception;
    }

    interface NorthboundSource {
        Snapshot latest(int topN) throws Exception;
    }

    private static final long CACHE_MS = 10 * 60 * 1000L;

    private final MarginSource margin;
    private final NorthboundSource northbound;

    private volatile List<MarketPoint> marketCache;
    private volatile long marketAt;
    private volatile Snapshot northCache;
    private volatile long northAt;

    @com.jujin.freeway.ioc.annotation.Inject
    public MoneyFlowAbility(MarginClient marginClient, NorthboundClient northboundClient) {
        this.margin = marginClient == null ? null : new MarginSource() {
            @Override public List<MarketPoint> marketHistory(int limit) throws Exception {
                return marginClient.marketHistory(limit);
            }
            @Override public List<StockPoint> stockHistory(String code, int limit) throws Exception {
                return marginClient.stockHistory(code, limit);
            }
        };
        this.northbound = northboundClient == null ? null
            : northboundClient::latest;
    }

    static MoneyFlowAbility withSources(MarginSource margin, NorthboundSource northbound) {
        return new MoneyFlowAbility(margin, northbound);
    }

    /** 内部构造：source 与注入实现二选一。 */
    private MoneyFlowAbility(MarginSource margin, NorthboundSource northbound) {
        this.margin = margin;
        this.northbound = northbound;
    }

    @Override public String id() { return "moneyflow"; }
    @Override public String title() { return "资金面"; }
    @Override public String whenToUse() {
        return "判断政策脉冲能否延续、杠杆资金是否真的进场时查两融余额与融资净买入；"
            + "需要北向成交活跃度/活跃股时查北向（注意：北向每日净流入已停止披露）。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(marginTool(), northboundTool());
    }

    private ToolDef marginTool() {
        return ToolDef.builder("get_margin_data")
            .description("**查两融/融资余额时用**（只读，市场级或个股）：返回最近 N 个交易日的"
                + "融资余额、融资净买入、两融余额、融资余额占流通市值比；市场级为沪深两市合计。"
                + "数据为交易所 T+1 汇总。给 code 时返回该股融资融券明细。")
            .param("periods", "integer", false, "回看交易日数（默认 20，1–120）")
            .param("code", "string", false, "6 位股票代码；省略返回全市场合计")
            .readOnly().timeoutMs(30_000)
            .executor(args -> {
                if (margin == null) return "两融数据源未接入";
                int periods = 20;
                Integer rawPeriods = args != null ? args.getInt("periods") : null;
                if (rawPeriods != null) periods = Math.max(1, Math.min(120, rawPeriods));
                String rawCode = args != null ? args.getString("code") : null;
                String code = args != null ? DataUtils.codeArg(args) : null;
                if (rawCode != null && !rawCode.isBlank() && code == null) {
                    return "非法股票代码: " + rawCode;
                }
                try {
                    if (code != null) return JsonUtils.toJson(stock(code, periods));
                    return JsonUtils.toJson(market(periods));
                } catch (Exception e) {
                    return "两融源端暂无数据: " + DataUtils.errorMessage(e);
                }
            })
            .build();
    }

    private ToolDef northboundTool() {
        return ToolDef.builder("get_northbound")
            .description("**查北向资金时用**（只读）：最近交易日的北向成交总额（沪股通/深股通）"
                + "与前 N 大活跃股成交额。**不提供每日净流入**——沪深港交易所自 2024-08-19 起"
                + "停止披露北向每日净买入，成交额只能说明活跃度、不能判断方向。")
            .param("top", "integer", false, "活跃股数量（默认 10，1–20）")
            .readOnly().timeoutMs(30_000)
            .executor(args -> {
                if (northbound == null) return "北向数据源未接入";
                int top = 10;
                Integer rawTop = args != null ? args.getInt("top") : null;
                if (rawTop != null) top = Math.max(1, Math.min(20, rawTop));
                try {
                    var snap = cachedNorth(top);
                    return JsonUtils.toJson(northbound(snap));
                } catch (Exception e) {
                    return "北向源端暂无数据: " + DataUtils.errorMessage(e);
                }
            })
            .build();
    }

    private Map<String, Object> market(int periods) throws Exception {
        var points = cachedMarket(Math.max(periods, 20));
        var out = new LinkedHashMap<String, Object>();
        out.put("source", "eastmoney-margin");
        out.put("asOf", TimeUtils.nowCn().toString());
        if (points.isEmpty()) return out;
        var latest = points.get(0);
        double prevBalance = points.size() > 1 ? points.get(1).financingBalance() : latest.financingBalance();
        double d5 = 0, d10 = 0;
        for (int i = 0; i < Math.min(5, points.size()); i++) d5 += points.get(i).financingNet();
        for (int i = 0; i < Math.min(10, points.size()); i++) d10 += points.get(i).financingNet();
        out.put("latest", pointMap(latest));
        var change = new LinkedHashMap<String, Object>();
        change.put("d1BalanceYi", yi(latest.financingBalance() - prevBalance));
        change.put("d5NetYi", yi(d5));
        change.put("d10NetYi", yi(d10));
        if (points.size() > 10) {
            change.put("balanceVs10dAgoYi",
                yi(latest.financingBalance() - points.get(10).financingBalance()));
        }
        out.put("change", change);
        var history = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < Math.min(periods, points.size()); i++) {
            var p = points.get(i);
            var m = new LinkedHashMap<String, Object>();
            m.put("date", p.date().toString());
            m.put("financingBalanceYi", yi(p.financingBalance()));
            m.put("financingNetYi", yi(p.financingNet()));
            m.put("totalBalanceYi", yi(p.totalBalance()));
            history.add(m);
        }
        out.put("history", history);
        return out;
    }

    private Map<String, Object> stock(String code, int periods) throws Exception {
        var points = margin.stockHistory(code, periods);
        var out = new LinkedHashMap<String, Object>();
        out.put("source", "eastmoney-margin");
        out.put("code", code);
        out.put("asOf", TimeUtils.nowCn().toString());
        if (points.isEmpty()) return out;
        var latest = points.get(0);
        var lm = new LinkedHashMap<String, Object>();
        lm.put("date", latest.date().toString());
        lm.put("financingBalanceYi", yi(latest.financingBalance()));
        lm.put("financingBuyYi", yi(latest.financingBuy()));
        lm.put("financingRepayYi", yi(latest.financingRepay()));
        lm.put("financingNetYi", yi(latest.financingNet()));
        lm.put("lendingBalanceYi", yi(latest.lendingBalance()));
        lm.put("totalBalanceYi", yi(latest.totalBalance()));
        out.put("latest", lm);
        var history = new ArrayList<Map<String, Object>>();
        for (var p : points) {
            var m = new LinkedHashMap<String, Object>();
            m.put("date", p.date().toString());
            m.put("financingBalanceYi", yi(p.financingBalance()));
            m.put("financingNetYi", yi(p.financingNet()));
            m.put("totalBalanceYi", yi(p.totalBalance()));
            history.add(m);
        }
        out.put("history", history);
        return out;
    }

    private Map<String, Object> pointMap(MarketPoint p) {
        var m = new LinkedHashMap<String, Object>();
        m.put("date", p.date().toString());
        m.put("financingBalanceYi", yi(p.financingBalance()));
        m.put("financingBuyYi", yi(p.financingBuy()));
        m.put("financingRepayYi", yi(p.financingRepay()));
        m.put("financingNetYi", yi(p.financingNet()));
        m.put("lendingBalanceYi", yi(p.lendingBalance()));
        m.put("totalBalanceYi", yi(p.totalBalance()));
        if (p.financingBalancePct() != null) m.put("financingBalancePct", p.financingBalancePct());
        return m;
    }

    private Map<String, Object> northbound(Snapshot snap) {
        var out = new LinkedHashMap<String, Object>();
        out.put("source", snap.source());
        out.put("asOf", snap.date() != null ? snap.date().toString() : null);
        out.put("netAvailable", snap.netAvailable());
        out.put("note", snap.note());
        var t = snap.turnover();
        var tm = new LinkedHashMap<String, Object>();
        tm.put("date", t.date().toString());
        tm.put("totalYi", t.totalYi());
        tm.put("shYi", t.shYi());
        tm.put("szYi", t.szYi());
        tm.put("totalDeals", t.totalDeals());
        out.put("turnover", tm);
        var top = new ArrayList<Map<String, Object>>();
        for (var s : snap.top()) {
            var m = new LinkedHashMap<String, Object>();
            m.put("code", s.code());
            m.put("name", s.name());
            m.put("channel", s.channel());
            m.put("turnoverYi", s.turnoverYi());
            m.put("mutualRatio", s.mutualRatio());
            m.put("changePct", s.changePct());
            top.add(m);
        }
        out.put("top", top);
        return out;
    }

    private List<MarketPoint> cachedMarket(int limit) throws Exception {
        long now = System.currentTimeMillis();
        if (marketCache != null && now - marketAt < CACHE_MS && marketCache.size() >= Math.min(limit, 120)) {
            return marketCache;
        }
        var fetched = margin.marketHistory(Math.max(limit, 120));
        if (fetched != null) {
            marketCache = fetched;
            marketAt = now;
        }
        return fetched == null ? List.of() : fetched;
    }

    private Snapshot cachedNorth(int top) throws Exception {
        long now = System.currentTimeMillis();
        if (northCache != null && now - northAt < CACHE_MS
            && northCache.top().size() >= top) {
            return northCache;
        }
        var fetched = northbound.latest(top);
        northCache = fetched;
        northAt = now;
        return fetched;
    }

    private static double yi(double yuan) { return Math.round(yuan / 1e8 * 100.0) / 100.0; }
}
