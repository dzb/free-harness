package com.jujin.harness.app.ops;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.app.MetricsCollector;
import com.jujin.harness.app.profile.InvestorProfile;
import com.jujin.harness.app.profile.UserProfileStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockQuote;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.market.cache.NewsCache;
import com.jujin.harness.market.health.SourceHealth;
import com.jujin.harness.market.health.SourceMeta;
import com.jujin.harness.market.service.QuoteService;
import com.jujin.harness.market.store.AdjustmentFactorStore;
import com.jujin.harness.market.store.CorporateEventStore;
import com.jujin.harness.market.store.KLineStore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 运维观测 + 画像 + 批量报价（第三梯队第二/三档，全部只读）。
 *
 * <p>工具返回**刻意精简**：health 检查项截断 20 条、metrics 只留回答用得上的字段、
 * factors 只给版本/覆盖/缺口结论、batch_quotes 每只一行。运维端点原样转储在对话里
 * 既贵又难读。
 *
 * <p>与 HTTP 端点的差异（有意）：
 * <ul>
 *   <li>{@code get_health} 不做 {@code /api/health/all} 里的**实时新闻请求**（那会阻塞
 *       工具 10s+），改为本地缓存新鲜度 + 数据源健康台账；</li>
 *   <li>{@code get_metrics} 端点当前只有 adapters 的 count/avg/min/max（无 p50/p95），
 *       工具按"慢接口 top3（按 avgMs）"给，并如实标注缺 p50/p95；</li>
 *   <li>{@code get_profile} 与 {@code /api/profile} 同源（UserProfileStore），无画像时
 *       明确提示去 {@code /profile} 设置，**不触发 guidance 写流程**。</li>
 * </ul>
 */
public final class OpsAbility implements Ability {

    /** 依赖取数口（测试注入；生产由本类适配注入的服务）。 */
    interface Deps {
        Map<String, String> healthChecks();
        Map<String, Object> metricsReport();
        Optional<Map<String, Object>> factorSummary(String code);
        Optional<Map<String, Object>> profile(String userId);
        Map<String, StockQuote> quotes(List<String> codes) throws Exception;
    }

    /** 长列表截断上限（health 检查项）。 */
    static final int MAX_CHECKS = 20;
    /** 批量报价只数范围。 */
    static final int MIN_BATCH = 2;
    static final int MAX_BATCH = 20;

    private final Deps deps;

    @com.jujin.freeway.ioc.annotation.Inject
    public OpsAbility(KLineStore klineStore, NewsCache newsCache, MetricsCollector metrics,
                      AdjustmentFactorStore factorStore, CorporateEventStore eventStore,
                      UserProfileStore profiles, QuoteService quotes) {
        this(new Deps() {
            @Override public Map<String, String> healthChecks() {
                var checks = new LinkedHashMap<String, String>();
                checks.put("server", "ok");
                checks.put("kline_store", klineStore != null
                    && klineStore.count("600519", Market.CN, KLineStore.Period.DAILY) > 0
                    ? "ok" : "empty");
                checks.put("news_cache", newsCache != null
                    && newsCache.latestDate("600519").isPresent() ? "ok" : "empty");
                var snap = SourceHealth.snapshot();
                long available = snap.stream().filter(r -> Boolean.TRUE.equals(r.get("available")))
                    .count();
                checks.put("data_sources", available + "/" + snap.size() + " available");
                return checks;
            }

            @Override public Map<String, Object> metricsReport() {
                return metrics != null ? metrics.report() : Map.of();
            }

            @Override public Optional<Map<String, Object>> factorSummary(String code) {
                var out = new LinkedHashMap<String, Object>();
                out.put("code", code);
                var cov = klineStore != null
                    ? klineStore.coverageRow(code, Market.CN, KLineStore.Period.DAILY,
                        KLineStore.ADJUST_NONE)
                    : Optional.<KLineStore.CoverageRow>empty();
                cov.ifPresent(c -> {
                    out.put("factorVersion", c.factorVersion());
                    out.put("factorFrom", c.factorFirstDate() != null
                        ? c.factorFirstDate().toString() : null);
                    out.put("factorTo", c.factorLastDate() != null
                        ? c.factorLastDate().toString() : null);
                    out.put("priceFrom", c.firstDate() != null ? c.firstDate().toString() : null);
                    out.put("priceTo", c.lastDate() != null ? c.lastDate().toString() : null);
                    boolean gap = c.factorFirstDate() != null && c.firstDate() != null
                        && c.factorFirstDate().isAfter(c.firstDate());
                    out.put("factorGap", gap);
                });
                out.put("factorCount", factorStore != null
                    ? factorStore.count(code, Market.CN) : 0);
                out.put("events", eventStore != null
                    ? eventStore.events(code, Market.CN).size() : 0);
                return Optional.of(out);
            }

            @Override public Optional<Map<String, Object>> profile(String userId) {
                if (profiles == null) return Optional.empty();
                return profiles.load(userId).map(OpsAbility::profileMap);
            }

            @Override public Map<String, StockQuote> quotes(List<String> codes) throws Exception {
                return quotes != null ? quotes.snapshotBatch(codes) : Map.of();
            }
        });
    }

    /** 单测构造。 */
    OpsAbility(Deps deps) { this.deps = deps; }

    @Override public String id() { return "ops-status"; }

    @Override public String title() { return "系统自检与画像"; }

    @Override public String whenToUse() {
        return "用户问系统状态/为什么慢（get_health/get_metrics）、复权口径为什么不一致"
            + "（get_factors）、我的投资风格（get_profile）或一次查多只报价（batch_quotes）时用。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(getHealthTool(), getMetricsTool(), getFactorsTool(),
            getProfileTool(run), batchQuotesTool());
    }

    // ── 自检 ────────────────────────────────────────────────

    private ToolDef getHealthTool() {
        return ToolDef.builder("get_health")
            .description("**用户问「系统状态怎么样 / 有没有问题」时用**（只读）：整体 up/degraded/down，"
                + "以及各检查项状态（服务/本地K线/新闻缓存/数据源可用数）。检查项超过 "
                + MAX_CHECKS + " 条会截断并给总数。")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                Map<String, String> checks;
                try {
                    checks = deps.healthChecks();
                } catch (Exception e) {
                    return "{\"overall\":\"down\",\"checks\":[],\"error\":\""
                        + esc("健康检查失败: " + msg(e)) + "\"}";
                }
                var out = new LinkedHashMap<String, Object>();
                var list = new ArrayList<Map<String, Object>>();
                boolean anyBad = false;
                boolean coreDown = false;
                int i = 0;
                for (var e : checks.entrySet()) {
                    if (i++ >= MAX_CHECKS) break;
                    boolean ok = "ok".equals(e.getValue());
                    if (!ok) anyBad = true;
                    if ("kline_store".equals(e.getKey()) && !ok) coreDown = true;
                    var item = new LinkedHashMap<String, Object>();
                    item.put("name", e.getKey());
                    item.put("status", e.getValue());
                    list.add(item);
                }
                out.put("overall", coreDown ? "down" : (anyBad ? "degraded" : "up"));
                out.put("checks", list);
                if (checks.size() > MAX_CHECKS) out.put("checksTotal", checks.size());
                return JsonUtils.toJson(out);
            })
            .build();
    }

    /** metrics 精简：uptime / 诊断成功率（错误率）/ 缓存命中 / 最慢接口 top3 / LLM。 */
    private ToolDef getMetricsTool() {
        return ToolDef.builder("get_metrics")
            .description("**用户问「为什么慢 / 系统负载如何」时用**（只读，精简 KB 级）："
                + "运行时长、诊断成功/错误率、缓存命中率、最慢接口 top3（按平均耗时；"
                + "当前指标无 p50/p95，如实标注）、LLM token。不含请求明细。")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                Map<String, Object> raw;
                try {
                    raw = deps.metricsReport();
                } catch (Exception e) {
                    return "{\"error\":\"" + esc("指标读取失败: " + msg(e)) + "\"}";
                }
                return JsonUtils.toJson(compactMetrics(raw));
            })
            .build();
    }

    /** 纯函数：原始 report → 精简视图（可测）。 */
    static Map<String, Object> compactMetrics(Map<String, Object> raw) {
        var out = new LinkedHashMap<String, Object>();
        if (raw == null) return out;
        if (raw.get("uptime") != null) out.put("uptime", raw.get("uptime"));

        Object diagObj = raw.get("diagnosis");
        if (diagObj instanceof Map<?, ?> diag) {
            var d = new LinkedHashMap<String, Object>();
            d.put("total", diag.get("total"));
            d.put("successRate", diag.get("successRate"));
            Object rate = diag.get("successRate");
            Object totalObj = diag.get("total");
            boolean hasSamples = totalObj instanceof Number tn && tn.longValue() > 0;
            // 没有样本时不能报"错误率 100%"（total=0 的 successRate 是占位值）
            d.put("errorRate", rate instanceof Number n && hasSamples
                ? Math.round((1 - n.doubleValue()) * 1000) / 1000.0 : null);
            d.put("lastDurationMs", diag.get("lastDurationMs"));
            out.put("diagnosis", d);
        }

        Object cacheObj = raw.get("cache");
        if (cacheObj instanceof Map<?, ?> cache) {
            out.put("cacheHitRate", cache.get("hitRate"));
        }

        Object adaptersObj = raw.get("adapters");
        if (adaptersObj instanceof Map<?, ?> adapters && !adapters.isEmpty()) {
            var rows = new ArrayList<Map<String, Object>>();
            for (var e : adapters.entrySet()) {
                if (!(e.getValue() instanceof Map<?, ?> stat)) continue;
                var r = new LinkedHashMap<String, Object>();
                r.put("name", String.valueOf(e.getKey()));
                r.put("count", stat.get("count"));
                r.put("avgMs", stat.get("avgMs"));
                r.put("maxMs", stat.get("maxMs"));
                rows.add(r);
            }
            rows.sort((a, b) -> Double.compare(num(b.get("avgMs")), num(a.get("avgMs"))));
            out.put("adaptersTotal", rows.size());
            out.put("slowestTop3", rows.subList(0, Math.min(3, rows.size())));
            out.put("latencyNote", "当前指标只有 count/avg/min/max，无 p50/p95");
        }

        Object llmObj = raw.get("llm");
        if (llmObj instanceof Map<?, ?> llm) {
            var l = new LinkedHashMap<String, Object>();
            l.put("tokensUsed", llm.get("tokensUsed"));
            l.put("cacheHitPercent", llm.get("cacheHitPercent"));
            out.put("llm", l);
        }
        return out;
    }

    // ── 因子口径 ────────────────────────────────────────────

    private ToolDef getFactorsTool() {
        return ToolDef.builder("get_factors")
            .description("**解释「为什么价格口径不一致 / 复权因子对不对」时用**（只读）："
                + "该码复权因子版本、覆盖区间、因子起点是否晚于行情起点（=缺口）、事件数与因子行数。")
            .param("code", "6 位股票代码")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                String code = com.jujin.harness.market.DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                var sum = deps.factorSummary(code);
                if (sum.isEmpty()) return "该码没有因子覆盖记录: " + code;
                return JsonUtils.toJson(sum.get());
            })
            .build();
    }

    // ── 画像 ────────────────────────────────────────────────

    private ToolDef getProfileTool(Bindings run) {
        return ToolDef.builder("get_profile")
            .description("**用户问「我的投资风格/风险偏好/持仓周期」时用**（只读）：返回画像；"
                + "没有画像时明确说「未设置，建议到 /profile 设置」——**不要**自己发起画像引导写流程。")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                String userId = run != null ? run.get("userId", String.class) : null;
                if (userId == null || userId.isBlank()) userId = "default";
                var p = deps.profile(userId);
                if (p.isEmpty()) {
                    return "{\"state\":\"none\",\"hint\":\"尚未设置投资画像，建议到 /profile 设置"
                        + "（设置后才能得到个性化推荐）；我不会在这里发起画像引导流程\"}";
                }
                return JsonUtils.toJson(p.get());
            })
            .build();
    }

    /** 画像 → 精简字段（枚举给中文标签）。 */
    static Map<String, Object> profileMap(InvestorProfile p) {
        var m = new LinkedHashMap<String, Object>();
        m.put("style", p.style() != null ? p.style().name() : null);
        m.put("riskTolerance", p.riskTolerance() != null
            ? p.riskTolerance().label() : null);
        m.put("horizon", p.horizon() != null ? p.horizon().label() : null);
        m.put("totalCapitalWan", p.totalCapital());
        m.put("maxSinglePositionWan", p.maxSinglePosition());
        m.put("updatedAt", p.updatedAt() != null ? p.updatedAt().toString() : null);
        return m;
    }

    // ── 批量报价 ────────────────────────────────────────────

    private ToolDef batchQuotesTool() {
        return ToolDef.builder("batch_quotes")
            .description("**用户一次问多只票的报价时用这个**（2–20 只；不要循环 get_quote）。"
                + "紧凑表格 code/name/price/changePct，逐只带 source/asOf/degraded。")
            .param("codes", "string[]，2–20 个 6 位代码")
            .readOnly().timeoutMs(20_000)
            .executor(args -> {
                var codes = new ArrayList<String>();
                if (args != null && args.getArray("codes") != null) {
                    var arr = args.getArray("codes");
                    for (int i = 0; i < arr.size(); i++) {
                        String norm = TickerNormalizer.normalize(String.valueOf(arr.getString(i)), Market.CN);
                        if (!norm.isEmpty()) codes.add(norm);
                    }
                } else if (args != null && args.getString("codes") != null) {
                    for (String c : args.getString("codes").split(",")) {
                        String norm = TickerNormalizer.normalize(c.trim(), Market.CN);
                        if (!norm.isEmpty()) codes.add(norm);
                    }
                }
                if (codes.size() < MIN_BATCH || codes.size() > MAX_BATCH) {
                    return "codes 需要 " + MIN_BATCH + "–" + MAX_BATCH + " 个合法代码（收到 " + codes.size() + "）";
                }
                Map<String, StockQuote> quotes;
                try {
                    quotes = deps.quotes(codes);
                } catch (Exception e) {
                    return "批量报价失败: " + msg(e);
                }
                var rows = new ArrayList<Map<String, Object>>();
                var today = com.jujin.harness.market.TimeUtils.nowCn();
                for (String code : codes) {
                    var q = quotes.get(code);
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

    // ── helpers ─────────────────────────────────────────────

    private static double num(Object v) { return v instanceof Number n ? n.doubleValue() : 0; }

    private static String msg(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    private static String esc(String s) { return s.replace("\\", "\\\\").replace("\"", "\\\""); }

    /** 测试/运维：检查项截断条数（文档引用）。 */
    static int maxChecks() { return MAX_CHECKS; }
}
