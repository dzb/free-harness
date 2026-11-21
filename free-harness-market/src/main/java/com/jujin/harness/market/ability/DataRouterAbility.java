package com.jujin.harness.market.ability;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.market.service.DataAvailabilityRouter;

import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.Market;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 数据路由工具面 — 决策逻辑单一真源在 {@link DataAvailabilityRouter}（data-router-design §1），
 * 本类只是它的 agent 工具壳：
 * <ul>
 *   <li>{@code resolve_data} — 只读决策（decideAll，"我知道什么/缺什么"）</li>
 *   <li>{@code ensure_data} — 执行式路由（STALE/MISSING → 采集 → 复核，一次调用闭环）</li>
 *   <li>{@code request_collection} — 窄语义保留（仅 K线；ensure_data 的 KLINE 分支同款）</li>
 * </ul>
 */
public final class DataRouterAbility implements Ability {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(DataRouterAbility.class);

    private final DataAvailabilityRouter router;
    private final com.jujin.harness.market.collector.DataCollector collector;
    private final com.jujin.harness.market.collector.UserActivitySignal activity;
    private final com.jujin.harness.market.service.CoverageService coverage;
    private final com.jujin.harness.market.collector.DataBackfillService backfill;
    private final com.jujin.freeway.ioc.symbol.SymbolSource symbols;

    /** 周/月线重建（PeriodsRebuildService 的取数口）。 */
    interface PeriodsOps {
        boolean start(Market market);
        Map<String, Object> status();
    }

    /** 事件同步/审计（CorporateEventSyncService 的取数口）。 */
    interface EventsOps {
        boolean enabled();
        int sync(String code);
        Map<String, Object> audit(String code);
    }

    private PeriodsOps periodsRebuild;
    private EventsOps eventSync;

    @com.jujin.freeway.ioc.annotation.Inject
    public DataRouterAbility(DataAvailabilityRouter router,
                             com.jujin.harness.market.collector.DataCollector collector,
                             com.jujin.harness.market.collector.UserActivitySignal activity,
                             com.jujin.harness.market.service.CoverageService coverage,
                             com.jujin.harness.market.collector.DataBackfillService backfill,
                             com.jujin.freeway.ioc.symbol.SymbolSource symbols,
                             com.jujin.harness.market.collector.PeriodsRebuildService periodsRebuild,
                             com.jujin.harness.market.collector.CorporateEventSyncService eventSyncService) {
        this.router = router;
        this.collector = collector;
        this.activity = activity;
        this.coverage = coverage;
        this.backfill = backfill;
        this.symbols = symbols;
        this.periodsRebuild = periodsRebuild == null ? null : new PeriodsOps() {
            @Override public boolean start(Market market) { return periodsRebuild.start(market); }
            @Override public Map<String, Object> status() { return periodsRebuild.status(); }
        };
        this.eventSync = eventSyncService == null ? null : new EventsOps() {
            @Override public boolean enabled() { return eventSyncService.enabled(); }
            @Override public int sync(String code) { return eventSyncService.syncFromHithink(code); }
            @Override public Map<String, Object> audit(String code) { return eventSyncService.evaluate(code); }
        };
    }

    /** 无容器构造（工具清单只读场景）。 */
    public DataRouterAbility(DataAvailabilityRouter router,
                             com.jujin.harness.market.collector.DataCollector collector) {
        this(router, collector, null, null, null, null, null, null);
    }

    /** 单测工厂：直接注入两个接缝（用工厂避免与 (router, collector) 的 null 二义）。 */
    static DataRouterAbility withOps(PeriodsOps periodsRebuild, EventsOps eventSync) {
        var a = new DataRouterAbility(null, null);
        a.periodsRebuild = periodsRebuild;
        a.eventSync = eventSync;
        return a;
    }

    @Override public String id() { return "data-router"; }

    /**
     * 触发采集 = 幂等的后台任务触发（采集器自带 single-flight + 限流护栏），
     * 无持仓副作用 → 显式放行（心跳"新鲜度补采"行动依赖此语义）。
     */
    @Override public boolean autoAllow(String toolName, boolean readOnly) {
        // 缺省语义（只读放行）必须保留——覆写时仅显式加宽写路径（采集触发幂等安全）；
        // 漏掉 readOnly 会把 resolve_data 也拦进审批（冒烟 2026-11-13 实测抓出）
        // 周/月线重建与事件同步：本地/低频、幂等（single-flight + 幂等 upsert），免审批；
        // 两者都写审计日志（谁在什么时候触发了什么），可追溯。
        return readOnly || "request_collection".equals(toolName) || "ensure_data".equals(toolName)
            || "rebuild_periods".equals(toolName) || "sync_events".equals(toolName);
    }

    @Override public String title() { return "数据路由"; }

    @Override public String whenToUse() {
        return "数据就绪路由：ensure_data 一次调用完成「缺什么→采集→复核」闭环（回测/诊断/指标"
            + "计算前必用）；resolve_data 只读查看一只股票本地数据覆盖全貌与路由建议"
            + "（get_quote/get_indicator 报无数据时的第一步）。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        var out = new ArrayList<ToolDef>();
        out.add(resolveDataTool());
        out.add(ensureDataTool());
        out.add(requestCollectionTool());
        out.add(marketCoverageTool());
        out.add(backfillDataTool());
        out.add(backfillProgressTool());
        out.add(sourceHealthTool());
        out.add(rebuildPeriodsTool());
        out.add(rebuildProgressTool());
        out.add(syncEventsTool());
        out.add(auditEventsTool());
        return List.copyOf(out);
    }

    /** 只读决策：全 topic 覆盖 + 建议（走 DataAvailabilityRouter.decideAll 单一真源）。 */
    private ToolDef resolveDataTool() {
        return ToolDef.builder("resolve_data")
            .description("**用户问「数据到哪一天 / 有多深 / 有没有缺口 / 最早到什么时候」时先查这个**。"
                + "数据路由决策——查一只股票本地库的数据覆盖全貌（K线/基本面/新闻/资金流的"
                + "深度、最早日、缺口段、最新日、状态与建议路径）。只读不触发采集；"
                + "要「缺了就补」用 ensure_data（单股）或 backfill_data（深度/全市场）。"
                + "任何「无数据」都先走这里 + backfill_data，不要直接说「不支持」。")
            .param("code", "6 位股票代码")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                String code = DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                var sb = new StringBuilder(code).append(" 数据路由:\n");
                // 最早日 + 缺口段（覆盖口径真源 = CoverageService，与 /api/data/coverage 同源）
                var described = coverage != null ? coverage.describe(code)
                    : java.util.Map.<String, Object>of();
                for (var d : router.decideAll(code)) {
                    sb.append("- ").append(d.topic()).append(": ").append(d.status())
                      .append("（").append(d.localCount()).append(" 条")
                      .append(d.freshest().map(f -> "，最新 " + f).orElse(""))
                      .append("）→ ").append(d.path())
                      .append("。").append(d.advice()).append('\n');
                    appendCoverage(sb, d.topic().name(), described);
                }
                return sb.toString();
            })
            .build();
    }

    /** 执行式路由：STALE/MISSING → 采集 → 复核，一次调用闭环（data-router-design §1.2）。 */
    private ToolDef ensureDataTool() {
        return ToolDef.builder("ensure_data")
            .description("数据就绪保障——对指定数据类（kline|fundamentals|news|fund_flow，缺省 kline+fundamentals）"
                + "执行「缺失/陈旧 → 采集 → 复核」闭环，返回 before→after 决策对比。"
                + "回测前、深度诊断前、指标计算前的标准动作。")
            .param("code", "6 位股票代码")
            .param("topics", "string", false, "逗号分隔: kline,fundamentals,news,fund_flow（缺省 kline,fundamentals）")
            .timeoutMs(120_000)
            .executor(args -> {
                String code = DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                if (activity != null) activity.touch();   // 让路信号：后台全量补数暂停
                var topics = new ArrayList<DataAvailabilityRouter.Topic>();
                String t = args != null ? args.getString("topics") : null;
                if (t != null && !t.isBlank()) {
                    for (String name : t.split(",")) {
                        try { topics.add(DataAvailabilityRouter.Topic.valueOf(name.strip().toUpperCase())); }
                        catch (Exception e) { return "未知 topic: " + name + "（可选 kline,fundamentals,news,fund_flow）"; }
                    }
                } else {
                    topics.add(DataAvailabilityRouter.Topic.KLINE);
                    topics.add(DataAvailabilityRouter.Topic.FUNDAMENTALS);
                }
                var sb = new StringBuilder(code).append(" 数据就绪:\n");
                for (var topic : topics) {
                    try {
                        var d = router.ensure(code, topic);
                        sb.append("- ").append(d.topic()).append(": ").append(d.status())
                          .append("（").append(d.localCount()).append(" 条")
                          .append(d.freshest().map(f -> "，最新 " + f).orElse(""))
                          .append("）\n  ").append(d.advice()).append('\n');
                    } catch (Exception e) {
                        sb.append("- ").append(topic).append(": ensure 失败 — ").append(e.getMessage()).append('\n');
                    }
                }
                return sb.toString();
            })
            .build();
    }

    /** 把「最早日 + 缺口」追加到 resolve_data 的每行下面（topic 名映射到覆盖报告的 key）。 */
    private static void appendCoverage(StringBuilder sb, String topic,
                                       java.util.Map<String, Object> described) {
        String key = switch (topic) {
            case "KLINE" -> "kline";
            case "FUNDAMENTALS" -> "fundamentals";
            default -> null;   // NEWS / FUND_FLOW 的滚动窗口在 market_coverage 里报
        };
        if (key == null) return;
        Object section = described.get(key);
        if (!(section instanceof java.util.Map<?, ?> m)) return;
        sb.append("    · 最早 ").append(m.get("earliest") != null ? m.get("earliest") : "—");
        Object gaps = m.get("gaps");
        if (gaps instanceof java.util.Map<?, ?> g) {
            Object segs = g.get("segments");
            if (segs instanceof java.util.List<?> list && !list.isEmpty()) {
                sb.append("，缺口 ").append(list.size()).append(" 段：").append(list.get(0));
                if (list.size() > 1) sb.append(" 等");
            } else {
                sb.append("，无缺口");
            }
        }
        sb.append('\n');
    }

    /** 只读覆盖报告（全市场聚合或单码）。 */
    private ToolDef marketCoverageTool() {
        return ToolDef.builder("market_coverage")
            .description("数据覆盖与缺口（只读）——全市场聚合或单只股票：日线最早/最新/覆盖数与缺口、"
                + "基本面季报缺口、新闻/资金流/公告的滚动窗口实际覆盖到哪天。"
                + "新闻类源端有上限，只报「实际能到 XXXX-XX」，不假装成功。")
            .param("code", "string", false, "6 位股票代码（省略 = 全市场聚合）")
            .param("topic", "string", false, "可选：kline|fundamentals|news|fundflow|announcements（只看一块）")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                if (coverage == null) return "覆盖服务不可用";
                String code = args != null ? args.getString("code") : null;
                String topic = args != null ? args.getString("topic") : null;
                var report = coverage.report("CN", code != null && !code.isBlank() ? code.trim() : null);
                var sb = new StringBuilder();
                sb.append(code != null && !code.isBlank() ? "覆盖 " + code : "全市场覆盖")
                  .append(":\n");
                for (var entry : report.entrySet()) {
                    if ("market".equals(entry.getKey()) || "code".equals(entry.getKey())) continue;
                    if (topic != null && !topic.isBlank() && !entry.getKey().equals(topic.trim())) continue;
                    sb.append("- ").append(entry.getKey()).append(": ");
                    if (entry.getValue() instanceof java.util.Map<?, ?> m) {
                        sb.append("earliest=").append(m.get("earliest"))
                          .append(", latest=").append(m.get("latest"));
                        if (m.containsKey("covered")) {
                            sb.append(", covered=").append(m.get("covered"))
                              .append('/').append(m.get("total"));
                        }
                        Object gaps = m.get("gaps");
                        if (gaps instanceof java.util.Map<?, ?> g) {
                            sb.append(", 缺口=").append(g.get("total")).append(" 处");
                        }
                        if (m.get("note") != null) sb.append("（").append(m.get("note")).append("）");
                    } else {
                        sb.append(entry.getValue());
                    }
                    sb.append('\n');
                }
                return sb.toString();
            })
            .build();
    }

    /** 显式深补（走窗口外层 + 水位线引擎；since 早于地板明确拒绝）。 */
    private ToolDef backfillDataTool() {
        return ToolDef.builder("backfill_data")
            .description("**用户说「补数据 / 回填 / 补到某年 / 补齐 / 数据覆盖到什么时候」时用这个**。"
                + "深度补数（异步启动，立即返回）——按窗口从近到远补到 since，支持断点续补；"
                + "只补 kline_daily 与 fundamentals（周/月线用 periods/rebuild 派生）。"
                + "since 早于数据地板 " + com.jujin.harness.kernel.CollectSettings.DEFAULT_KLINE_EARLIEST
                + " 会被拒绝；放宽到默认窗口以外会写审计日志。")
            .param("code", "string", false, "6 位股票代码（与 all 二选一）")
            .param("all", "string", false, "填 \"true\" = 全市场")
            .param("phases", "string", false, "逗号分隔：kline_daily,fundamentals（缺省两者）")
            .param("since", "string", false, "起始日 YYYY-MM-DD（缺省跟随统一窗口 collect.historyYears）")
            .timeoutMs(15_000)
            .executor(args -> {
                // 参数校验先于服务可用性：非法请求在任何状态下都该得到明确的参数错误
                String code = args != null ? args.getString("code") : null;
                boolean all = args != null && "true".equalsIgnoreCase(String.valueOf(args.get("all")));
                String phasesRaw = args != null ? args.getString("phases") : null;
                String sinceRaw = args != null ? args.getString("since") : null;

                if ((code == null || code.isBlank()) && !all) {
                    return "参数校验失败：需要 code 或 all=true";
                }
                java.time.LocalDate since;
                try {
                    since = sinceRaw != null && !sinceRaw.isBlank()
                        ? java.time.LocalDate.parse(sinceRaw.trim())
                        : com.jujin.harness.kernel.CollectSettings.yearAlignedSince(
                            com.jujin.harness.market.TimeUtils.nowCn(), historyYears());
                } catch (Exception e) {
                    return "参数校验失败：since 需为 YYYY-MM-DD（" + sinceRaw + "）";
                }
                if (com.jujin.harness.kernel.CollectSettings.beforeFloor(since)) {
                    return "参数校验失败：" + com.jujin.harness.kernel.CollectSettings.floorMessage(since);
                }
                var defaultSince = com.jujin.harness.kernel.CollectSettings.yearAlignedSince(
                    com.jujin.harness.market.TimeUtils.nowCn(), historyYears());
                if (since.isBefore(defaultSince)) {
                    // 放宽到默认窗口以外 → 审计日志（谁 / 范围 / 时间），不做静默放行
                    LOG.info("[audit] agent 显式深补超出默认窗口：who=agent(backfill_data) "
                        + "since={} default={} scope={} at={}",
                        since, defaultSince, all ? "全市场" : code,
                        java.time.Instant.now());
                }
                var phases = new java.util.LinkedHashSet<String>();
                if (phasesRaw != null && !phasesRaw.isBlank()) {
                    for (String p : phasesRaw.split(",")) {
                        String t = p.trim();
                        if (!t.isEmpty()) phases.add(t);
                    }
                } else {
                    phases.add("kline_daily");
                    phases.add("fundamentals");
                }
                if (backfill == null) return "回填服务不可用";
                final var runPhases = java.util.Set.copyOf(phases);
                final java.time.LocalDate runSince = since;
                final String runCode = code != null && !code.isBlank() ? code.trim() : null;
                final boolean runAll = all;
                if (backfill.isRunning()) {
                    return "回填已在运行（单飞）——先等当前任务结束，或用 /api/data/backfill/progress 观察进度";
                }
                if (activity != null) activity.touch();   // 让路信号：后台全量暂停
                Thread.ofVirtual().name("agent-backfill").start(() -> {
                    try {
                        backfill.backfill(runPhases,
                            runAll ? null : java.util.List.of(runCode), runSince);
                    } catch (Exception e) {
                        LOG.warn("[audit] agent backfill_data failed: {}", e.getMessage());
                    }
                });
                return "已启动深补：since=" + since + "，范围=" + (runAll ? "全市场" : runCode)
                    + "，阶段=" + runPhases + "（异步；进度见 /api/data/backfill/progress）";
            })
            .build();
    }

    /**
     * 补数进度（只读）：读 {@code DataBackfillService.loadProgress()} 并**去掉明细**
     * （doneCodes/errors 会让返回跑到几十 KB）。
     */
    private ToolDef backfillProgressTool() {
        return ToolDef.builder("get_backfill_progress")
            .description("**用户问「补数跑到哪了 / 补完了吗」时用这个**（发起补数用 backfill_data）。"
                + "返回运行状态、sinceDate、当前取数源 source（tencent/eastmoney）、各阶段 completed/total/errorCount/sourceRejected；暂停时带 "
                + "pausedReason/pausedUntil（到期自动续跑）。不含 doneCodes 与 errors 明细。可传 phase 只看一个阶段。")
            .param("phase", "string", false, "只看某个阶段（如 kline_daily / fundamentals）")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (backfill == null) return "回填服务不可用";
                String only = args != null ? args.getString("phase") : null;
                var p = backfill.loadProgress();
                var sb = new StringBuilder();
                sb.append("{\"running\":").append(backfill.isRunning())
                  .append(",\"status\":\"").append(p.status).append("\"");
                if (p.sinceDate != null) sb.append(",\"sinceDate\":\"").append(p.sinceDate).append("\"");
                // 当前取数源（tencent/eastmoney）——切源后如实告诉用户这批是谁补的
                if (backfill.currentSource() != null) {
                    sb.append(",\"source\":\"").append(backfill.currentSource()).append("\"");
                }
                if (backfill.eastmoneySticky()) {
                    sb.append(",\"sourceSticky\":true");
                }
                sb.append(",\"normalizerRejected\":").append(backfill.normalizerRejected());
                if (p.startedAt != null) sb.append(",\"startedAt\":\"").append(p.startedAt).append("\"");
                if (p.completedAt != null) sb.append(",\"updatedAt\":\"").append(p.completedAt).append("\"");
                var paused = backfill.pausedReason();
                if (paused != null) sb.append(",\"pausedReason\":\"").append(paused).append("\"");
                // 暂停→自动续跑时间点（限流等待不算暂停，不会出现在这里）
                if (backfill.pausedUntilIso() != null) {
                    sb.append(",\"pausedUntil\":\"").append(backfill.pausedUntilIso()).append("\"");
                }
                sb.append(",\"phases\":{");
                boolean first = true;
                for (var e : p.phases.entrySet()) {
                    if (only != null && !only.isBlank() && !e.getKey().equals(only.strip())) continue;
                    var ph = e.getValue();
                    if (!first) sb.append(',');
                    first = false;
                    sb.append("\"").append(e.getKey()).append("\":{")
                      .append("\"status\":\"").append(ph.status).append("\",")
                      .append("\"completed\":").append(ph.completed).append(',')
                      .append("\"total\":").append(ph.total).append(',')
                      .append("\"errorCount\":").append(ph.errors.size()).append(',')
                      .append("\"sourceRejected\":").append(ph.sourceRejected).append('}');
                }
                sb.append("}}");
                return sb.toString();
            })
            .build();
    }

    /**
     * 数据源健康度（只读）：让 agent 自己看到延迟/成功率/限流——它看不到真实网络。
     */
    /** 周/月线重建（异步，纯本地派生）。 */
    private ToolDef rebuildPeriodsTool() {
        return ToolDef.builder("rebuild_periods")
            .description("**深补或修复日线后用这个重建周/月线**（异步、纯本地派生，不消耗数据源配额）。"
                + "已在跑时返回进行中（single-flight）；进度用 get_rebuild_progress 查。")
            .param("market", "string", false, "市场（默认 CN）")
            .timeoutMs(10_000)
            .executor(args -> {
                if (periodsRebuild == null) return "周/月线重建服务不可用";
                String raw = args != null ? args.getString("market") : null;
                if (raw != null && !raw.isBlank() && !"CN".equalsIgnoreCase(raw.strip())) {
                    return "目前只支持 CN 市场（收到: " + raw + "）";
                }
                boolean started = periodsRebuild.start(Market.CN);
                // 审计日志：谁/何时/触发了什么（免审批工具的追溯面）
                LOG.info("[audit] tool=rebuild_periods market=CN started={}", started);
                return started
                    ? "{\"state\":\"started\",\"market\":\"CN\",\"hint\":\"异步重建中，"
                        + "用 get_rebuild_progress 查进度；纯本地计算、不消耗数据源配额\"}"
                    : "{\"state\":\"running\",\"market\":\"CN\",\"hint\":\"已有一轮重建在跑，"
                        + "用 get_rebuild_progress 查进度，不要重复触发\"}";
            })
            .build();
    }

    /** 周/月线重建进度（只读）。 */
    private ToolDef rebuildProgressTool() {
        return ToolDef.builder("get_rebuild_progress")
            .description("周/月线重建（rebuild_periods）的进度：running/done/total/failed。只读。")
            .param("market", "string", false, "市场（默认 CN）")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (periodsRebuild == null) return "周/月线重建服务不可用";
                return com.jujin.freeway.commons.json.JsonUtils.toJson(
                    new java.util.LinkedHashMap<>(periodsRebuild.status()));
            })
            .build();
    }

    /** 事件同步（按代码；hithink 事件 → 事件表 → 一致性通过才重建因子）。 */
    private ToolDef syncEventsTool() {
        return ToolDef.builder("sync_events")
            .description("**补分红送转/停牌等公司事件，供复权因子自愈**（按代码；幂等）。"
                + "事件写入后再做因子一致性校验，通过才重建因子；同步后建议 rebuild_periods。"
                + "注意：底层接口按 code 逐个同步（无市场级批量）。")
            .param("code", "6 位股票代码")
            .timeoutMs(60_000)
            .executor(args -> {
                if (eventSync == null) return "事件同步服务不可用";
                String code = DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                if (!eventSync.enabled()) {
                    return "事件源未配置（hithink API Key 缺失）——无法同步公司事件；"
                        + "行情数据不受影响";
                }
                int n = eventSync.sync(code);
                LOG.info("[audit] tool=sync_events code={} rebuiltFactors={}", code, n);
                if (n > 0) {
                    return "{\"state\":\"done\",\"code\":\"" + code + "\",\"synced\":" + n
                        + ",\"hint\":\"因子已按事件重建；建议再 rebuild_periods 派生周/月线\"}";
                }
                return "{\"state\":\"done\",\"code\":\"" + code + "\",\"synced\":0"
                    + ",\"hint\":\"未写入因子：无新事件 / 源端无数据 / 与官方口径发散被门控"
                    + "（详见日志）；可先用 audit_events 检查事件质量\"}";
            })
            .build();
    }

    /** 事件质量审计（只读，精简返回：列表截断到最近 20 条 + 总数）。 */
    private ToolDef auditEventsTool() {
        return ToolDef.builder("audit_events")
            .description("**检查事件数据是否齐全、有无异常**（只读）：事件法生成因子 vs 当前因子表"
                + "（比值法）的抽样对照（comparedDates/maxDiffAbs/bigDiffDates/verdict）。"
                + "长列表只回最近 20 条 + 总数。")
            .param("code", "6 位股票代码")
            .readOnly().timeoutMs(60_000)
            .executor(args -> {
                if (eventSync == null) return "事件同步服务不可用";
                String code = DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                var report = eventSync.audit(code);
                if (report == null) return "事件审计无结果（服务未返回）";
                return com.jujin.freeway.commons.json.JsonUtils.toJson(compact(report, 20));
            })
            .build();
    }

    /** 精简：列表截断到前 {@code limit} 条并补 {@code <key>Total}；保留标量字段。 */
    static Map<String, Object> compact(Map<String, Object> report, int limit) {
        var out = new java.util.LinkedHashMap<String, Object>();
        for (var e : report.entrySet()) {
            Object v = e.getValue();
            if (v instanceof java.util.List<?> list) {
                var head = new java.util.ArrayList<>(list.subList(0, Math.min(limit, list.size())));
                out.put(e.getKey(), head);
                out.put(e.getKey() + "Total", list.size());
                if (list.size() > limit) out.put("truncated", true);
            } else {
                out.put(e.getKey(), v);
            }
        }
        return out;
    }

    private ToolDef sourceHealthTool() {
        return ToolDef.builder("get_source_health")
            .description("查各数据源当前健康度与延迟（成功率/p50/p95/连续失败/限流冷却）。"
                + "**回答里要说明数据来自哪个源、是否降级**；某个源不可用时优先换源而不是放弃。"
                + "回答里若引用了降级数据，先用这个工具确认当前各源状态再解释。")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                var rows = com.jujin.harness.market.health.SourceHealth.snapshot();
                if (rows.isEmpty()) return "暂无数据源调用记录（还没有请求过任何源）";
                var sb = new StringBuilder();
                for (var r : rows) {
                    sb.append("- ").append(r.get("source")).append('/').append(r.get("op"))
                      .append(": 成功率=").append(r.get("successRate"))
                      .append(" p50=").append(r.get("p50Ms")).append("ms")
                      .append(" p95=").append(r.get("p95Ms")).append("ms")
                      .append(" 连续失败=").append(r.get("consecutiveFails"))
                      .append(" 可用=").append(r.get("available"));
                    long cd = r.get("cooldownMs") instanceof Number n ? n.longValue() : 0;
                    if (cd > 0) sb.append(" 冷却剩余=").append(cd / 1000).append('s');
                    sb.append('\n');
                }
                return sb.toString();
            })
            .build();
    }

    /** collect.historyYears（缺省 3）——与首启/后台同一口径。 */
    private int historyYears() {
        String raw = symbols != null
            ? symbols.resolve(com.jujin.harness.kernel.CollectSettings.HISTORY_YEARS_KEY, null) : null;
        return com.jujin.harness.kernel.CollectSettings.parseYears(raw);
    }

    /** 采集请求（窄语义：仅 K线；ensure_data 的 KLINE 分支同款）。 */
    private ToolDef requestCollectionTool() {
        return ToolDef.builder("request_collection")
            .description("触发一只股票的 K线采集（同步，完成后入库）。一般用 ensure_data 替代"
                + "（含基本面与复核闭环）。全市场采集不在此列（那是调度器的事）。")
            .param("code", "6 位股票代码")
            .timeoutMs(60_000)
            .executor(args -> {
                String code = DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                if (activity != null) activity.touch();   // 让路信号：后台全量补数暂停
                if (collector == null) return "采集服务不可用";
                try {
                    int bars = collector.collectOne(code);
                    return "采集完成: " + bars + " 根 K 线入库（" + code + "）";
                } catch (java.io.IOException busy) {
                    return "采集繁忙: " + busy.getMessage() + " — 稍后重试";
                } catch (Exception e) {
                    return "采集失败: " + e.getMessage();
                }
            })
            .build();
    }

}
