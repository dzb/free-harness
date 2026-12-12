package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.client.EastmoneyResearchReportClient;
import com.jujin.harness.market.client.EastmoneyResearchReportClient.Report;
import com.jujin.harness.market.store.ResearchReportStore;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 卖方研报元数据（东方财富）— 只读查询 + 本地缓存。
 *
 * <p>与 {@code get_consensus} 的分工：一致预期是数值（EPS/PE 预测），这里是个股研报
 * 的标题/机构/分析师/评级/链接——回答"最近谁怎么看、观点是什么"，不落 PDF 全文。
 *
 * <p>缓存 24h：同一代码当天重复查询不再打东财；接口失败时若有本地缓存则降级返回。
 */
public final class ResearchReportAbility implements Ability {

    /** 研报取数口（单测注入；生产为 EastmoneyResearchReportClient）。 */
    interface ReportSource {
        List<Report> fetch(String code, LocalDate from, LocalDate to, int max) throws Exception;
    }

    private static final Duration CACHE_TTL = Duration.ofHours(24);

    private final ResearchReportStore store;
    private final ReportSource source;

    @com.jujin.freeway.ioc.annotation.Inject
    public ResearchReportAbility(ResearchReportStore store,
                                 EastmoneyResearchReportClient client) {
        this(store, client == null ? null : client::fetch);
    }

    /** 单测工厂。 */
    static ResearchReportAbility withSource(ResearchReportStore store, ReportSource source) {
        return new ResearchReportAbility(store, source);
    }

    private ResearchReportAbility(ResearchReportStore store, ReportSource source) {
        this.store = store;
        this.source = source;
    }

    @Override public String id() { return "research-reports"; }

    @Override public String title() { return "卖方研报"; }

    @Override public String whenToUse() {
        return "用户问「最近有哪些券商研报 / 机构怎么看 / 评级和目标价」时查卖方研报元数据"
            + "（标题、机构、分析师、评级、预测 EPS/PE、PDF 链接）；只读，不含研报全文。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(searchTool());
    }

    private ToolDef searchTool() {
        return ToolDef.builder("search_research_reports").network()
            .description("**查个股卖方研报时用**（只读）：最近 N 天的研报元数据——标题、机构、"
                + "分析师、评级/变动、预测 EPS/PE、发布日期与 PDF 链接。只存元数据，不读全文；"
                + "同一代码 24h 内不重复拉取，接口失败时回退本地缓存。")
            .param("code", "6 位股票代码")
            .param("days", "integer", false, "回看天数（默认 90，1–365）")
            .param("org", "string", false, "机构名过滤（包含匹配）")
            .param("limit", "integer", false, "返回条数（默认 10，上限 30）")
            .readOnly().timeoutMs(25_000)
            .executor(args -> {
                String code = DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                if (store == null) return "研报存储未接入";
                int days = 90;
                Integer rawDays = args != null ? args.getInt("days") : null;
                if (rawDays != null) days = Math.max(1, Math.min(365, rawDays));
                int limit = 10;
                Integer rawLimit = args != null ? args.getInt("limit") : null;
                if (rawLimit != null) limit = Math.max(1, Math.min(30, rawLimit));
                String org = args != null ? args.getString("org") : null;
                var now = TimeUtils.nowCn();
                var from = now.minusDays(days);

                boolean fetched = false;
                String refreshError = null;
                if (source != null && stale(code)) {
                    try {
                        var reports = source.fetch(code, from, now, Math.max(limit * 3, 30));
                        store.upsertAll(reports);
                        store.markFetched(code);
                        fetched = true;
                    } catch (Exception e) {
                        refreshError = DataUtils.errorMessage(e);
                    }
                }

                var rows = store.query(code, from, org, limit);
                if (rows.isEmpty()) {
                    if (refreshError != null)
                        return "研报暂不可用（东财接口失败: " + refreshError + "），本地也无缓存";
                    return "本地无该码近期研报（东财接口暂无数据或尚未采集）";
                }
                var list = new ArrayList<Map<String, Object>>();
                for (var r : rows) {
                    var m = new LinkedHashMap<String, Object>();
                    m.put("publishDate", r.publishDate() != null ? r.publishDate().toString() : null);
                    m.put("title", r.title());
                    m.put("org", r.org());
                    m.put("analysts", r.analysts());
                    m.put("rating", r.rating());
                    m.put("ratingChange", r.ratingChange());
                    m.put("industry", r.industry());
                    m.put("epsThisYear", r.epsThis());
                    m.put("peThisYear", r.peThis());
                    m.put("epsNextYear", r.epsNext());
                    m.put("peNextYear", r.peNext());
                    m.put("pdf", r.pdfUrl());
                    list.add(m);
                }
                var out = new LinkedHashMap<String, Object>();
                out.put("code", code);
                out.put("count", list.size());
                out.put("source", "eastmoney-report");
                out.put("asOf", now.toString());
                out.put("refreshed", fetched);
                if (refreshError != null) out.put("degraded", "刷新失败，返回本地缓存: " + refreshError);
                out.put("reports", list);
                return JsonUtils.toJson(out);
            })
            .build();
    }

    private boolean stale(String code) {
        return store.latestFetched(code)
            .map(ts -> ts.isBefore(Instant.now().minus(CACHE_TTL)))
            .orElse(true);
    }
}
