package com.jujin.harness.market.ability;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.market.service.DataAvailabilityRouter;

import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.DataUtils;
import java.util.ArrayList;
import java.util.List;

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

    private final DataAvailabilityRouter router;
    private final com.jujin.harness.market.collector.DataCollector collector;
    private final com.jujin.harness.market.collector.UserActivitySignal activity;

    @com.jujin.freeway.ioc.annotation.Inject
    public DataRouterAbility(DataAvailabilityRouter router,
                             com.jujin.harness.market.collector.DataCollector collector,
                             com.jujin.harness.market.collector.UserActivitySignal activity) {
        this.router = router;
        this.collector = collector;
        this.activity = activity;
    }

    /** 无容器构造（工具清单只读场景）。 */
    public DataRouterAbility(DataAvailabilityRouter router,
                             com.jujin.harness.market.collector.DataCollector collector) {
        this(router, collector, null);
    }

    @Override public String id() { return "data-router"; }

    /**
     * 触发采集 = 幂等的后台任务触发（采集器自带 single-flight + 限流护栏），
     * 无持仓副作用 → 显式放行（心跳"新鲜度补采"行动依赖此语义）。
     */
    @Override public boolean autoAllow(String toolName, boolean readOnly) {
        // 缺省语义（只读放行）必须保留——覆写时仅显式加宽写路径（采集触发幂等安全）；
        // 漏掉 readOnly 会把 resolve_data 也拦进审批（冒烟 2026-11-13 实测抓出）
        return readOnly || "request_collection".equals(toolName) || "ensure_data".equals(toolName);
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
        return List.copyOf(out);
    }

    /** 只读决策：全 topic 覆盖 + 建议（走 DataAvailabilityRouter.decideAll 单一真源）。 */
    private ToolDef resolveDataTool() {
        return ToolDef.builder("resolve_data")
            .description("数据路由决策——查一只股票本地库的数据覆盖全貌（K线/基本面/新闻/资金流的"
                + "深度、最新日、状态与建议路径）。只读不触发采集；要「缺了就补」用 ensure_data。")
            .param("code", "6 位股票代码")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                String code = DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                var sb = new StringBuilder(code).append(" 数据路由:\n");
                for (var d : router.decideAll(code)) {
                    sb.append("- ").append(d.topic()).append(": ").append(d.status())
                      .append("（").append(d.localCount()).append(" 条")
                      .append(d.freshest().map(f -> "，最新 " + f).orElse(""))
                      .append("）→ ").append(d.path())
                      .append("。").append(d.advice()).append('\n');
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
