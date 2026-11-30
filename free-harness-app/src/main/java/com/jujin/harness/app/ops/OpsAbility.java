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
        Map<String, StockQuote> quotes(List<String> codes) throws Exception;
    }

    /** 长列表截断上限（health 检查项）。 */
    static final int MAX_CHECKS = 20;

    private final Deps deps;
    private com.jujin.harness.app.scheduler.SchedulerStatusAbility schedulerStatus;

    @com.jujin.freeway.ioc.annotation.Inject
    public OpsAbility(KLineStore klineStore, NewsCache newsCache, MetricsCollector metrics,
                      AdjustmentFactorStore factorStore, CorporateEventStore eventStore,
                      UserProfileStore profiles, QuoteService quotes,
                      com.jujin.harness.app.scheduler.SchedulerStatusAbility schedulerStatus) {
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

            

            

            @Override public Map<String, StockQuote> quotes(List<String> codes) throws Exception {
                return quotes != null ? quotes.snapshotBatch(codes) : Map.of();
            }
        });
        this.schedulerStatus = schedulerStatus;
    }

    /** 单测构造。 */
    OpsAbility(Deps deps) { this.deps = deps; this.schedulerStatus = null; }

    @Override public String id() { return "ops-status"; }

    @Override public String title() { return "系统自检与画像"; }

    @Override public String whenToUse() {
        return "用户问系统状态/为什么慢（get_health/get_metrics）"
            + "或定时任务状态（get_scheduler_status）时用。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        var out = new ArrayList<ToolDef>();
        out.add(getHealthTool());
        out.add(getMetricsTool());
        if (schedulerStatus != null) out.addAll(schedulerStatus.tools(run));
        return List.copyOf(out);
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

    

    // ── 画像 ────────────────────────────────────────────────

    

    /** 画像 → 精简字段（枚举给中文标签）。 */
    

    // ── 批量报价 ────────────────────────────────────────────

    

    // ── helpers ─────────────────────────────────────────────

    private static double num(Object v) { return v instanceof Number n ? n.doubleValue() : 0; }

    private static String msg(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    private static String esc(String s) { return s.replace("\\", "\\\\").replace("\"", "\\\""); }

    /** 测试/运维：检查项截断条数（文档引用）。 */
    static int maxChecks() { return MAX_CHECKS; }
}
