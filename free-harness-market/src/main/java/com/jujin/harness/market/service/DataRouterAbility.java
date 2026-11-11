package com.jujin.harness.market.service;
import com.jujin.harness.market.store.FinDataStore;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.harness.market.DataLayout;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.market.store.KlineStore;
import com.jujin.harness.market.collector.DataCollector;
import com.jujin.harness.agent.tool.ToolDef;
import java.util.ArrayList;
import java.util.List;

/**
 * 数据路由器 — 路由原则的代码化（assessment 五·补6 路由决策表）。
 *
 * <pre>
 *   结构化行情/财务 → 本地库 → 源 API 采集（web_search 永远做不了 OHLCV）
 *   实时报价        → 源 API 直连
 *   叙事性信息      → 本地缓存 → 源 API → web_search/fetch
 *   一次性核验      → web_search + fetch（沉淀 documents）
 * </pre>
 *
 * <p>agent 通过 {@code resolve_data} 工具调用本路由器：给它一个 code + 数据需求，
 * 它返回结构化的"该走哪条路"决策 + 每条路径的当前状态——让 agent **带着数据自知
 * 做规划**（Tianshu Sensorium 精髓），而不是撞了"无数据"才回头。
 *
 * <p>id 与类名统一为 data-router（2026-11-07 审计：原 id=data-catalog 与类名
 * 两个隐喻并存；工具返回的既是本地数据目录也是路由决策，以路由为准）。
 */
public final class DataRouterAbility implements Ability {

    private final KlineStore klineStore;
    private final DataCollector collector;
    private final com.jujin.harness.market.store.FinDataStore finDataStore;

    @com.jujin.freeway.ioc.annotation.Inject
    public DataRouterAbility(KlineStore klineStore, DataCollector collector,
                             com.jujin.harness.market.store.FinDataStore finDataStore) {
        this.klineStore = klineStore;
        this.collector = collector;
        this.finDataStore = finDataStore;
    }

    @Override public String id() { return "data-router"; }
    /**
     * 触发采集 = 幂等的后台任务触发（采集器自带 single-flight + 限流护栏），
     * 无持仓副作用 → 显式放行（心跳"新鲜度补采"行动依赖此语义，审计 P1）。
     */
    @Override public boolean autoAllow(String toolName, boolean readOnly) {
        return "request_collection".equals(toolName);
    }


    @Override public String title() { return "数据路由"; }

    @Override public String whenToUse() {
        return "路由决策：查一只股票在本地有哪些数据（K线深度/基本面/覆盖账本）、"
            + "该走本地还是采集还是 web_search。get_quote/get_indicator 报\"无数据\"、"
            + "回测前确认数据就绪、agent 需要感知\"我知道什么/缺什么\"时必用。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        var out = new ArrayList<ToolDef>();
        out.add(resolveDataTool());
        out.add(requestCollectionTool());
        return List.copyOf(out);
    }

    /** 路由决策：返回某只股票全维度的本地数据覆盖 + 建议行动。 */
    private ToolDef resolveDataTool() {
        return ToolDef.builder("resolve_data")
            .description("数据路由决策——查一只股票本地库的数据覆盖全貌（K线日线/周线/月线深度与最新日、"
                + "基本面记录数、复权因子窗口），返回结构化的\"该走哪条路\"建议（本地命中/需采集/需 web_search）。"
                + "回测前数据就绪确认、agent 数据自感知、get_quote/get_indicator 无数据时的第一步。")
            .param("code", "6 位股票代码")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                String code = code(args);
                if (code == null) return "code 参数缺失或非法";

                var sb = new StringBuilder(code).append(" 数据路由:\n");

                // ── K线日线 ──
                var last = klineStore.latestDate(code, com.jujin.harness.market.Market.CN,
                    KlineStore.Period.DAILY);
                var earliest = klineStore.earliestDate(code, com.jujin.harness.market.Market.CN,
                    KlineStore.Period.DAILY);
                long dailyBars = klineStore.count(code, com.jujin.harness.market.Market.CN,
                    KlineStore.Period.DAILY);
                sb.append("K线日线: ").append(dailyBars).append(" 根");
                if (earliest.isPresent() && last.isPresent())
                    sb.append("（").append(earliest.get()).append(" → ").append(last.get()).append("）");
                sb.append('\n');

                // ── 基本面 ──
                int finRows = finDataStore != null ? finDataStore.count(code) : 0;
                sb.append("基本面记录: ").append(finRows).append(" 行\n");

                // ── 路由建议 ──
                sb.append("\n建议:\n");
                if (dailyBars == 0) {
                    sb.append("→ K线缺失。路径: 采集入库（可建议用户触发 /api/data/collect?code=")
                      .append(code).append("）。web_search 不能提供结构化 OHLCV。\n");
                } else if (last.isPresent() && last.get().isBefore(java.time.LocalDate.now().minusDays(3))) {
                    sb.append("→ K线滞后（最新 ").append(last.get()).append("）。路径: 增量补采。")
                      .append("web_search 可查最新收盘价作为临时参考。\n");
                } else {
                    sb.append("→ K线本地命中且新鲜。直接走本地。\n");
                }
                if (finRows < 12) {
                    sb.append("→ 基本面不足（<12 行）。路径: 源 API 采集（FundamentalsClient）。")
                      .append("web_search 可查近期财报新闻但不可替代结构化数据。\n");
                }
                return sb.toString();
            })
            .build();
    }

    /** 采集请求：agent 发现缺失时触发单码采集。 */
    private ToolDef requestCollectionTool() {
        return ToolDef.builder("request_collection")
            .description("触发一只股票的本地数据采集（K线+基本面）。采集完成后数据入库，"
                + "后续 get_quote/get_indicator 走本地。全市场采集不在此列（那是调度器的事）。")
            .param("code", "6 位股票代码")
            .timeoutMs(60_000)
            .executor(args -> {
                String code = code(args);
                if (code == null) return "code 参数缺失或非法";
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

    private static String code(JsonObject args) {
        if (args == null) return null;
        String c = args.getString("code");
        if (c == null) return null;
        String norm = com.jujin.harness.market.TickerNormalizer.normalize(
            c.trim(), com.jujin.harness.market.Market.CN);
        return norm.isEmpty() ? null : norm;
    }
}
