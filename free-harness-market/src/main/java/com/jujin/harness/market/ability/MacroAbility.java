package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.client.EastmoneyMacroClient;
import com.jujin.harness.market.client.EastmoneyMacroClient.Point;
import com.jujin.harness.market.store.MacroStore;
import com.jujin.harness.market.store.db.BatchReadPool;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 宏观核心序列（市场级）— CPI/PPI/PMI/GDP/M2。
 *
 * <p>与股票数据分开：不进 per-code 的 ensure_data 路由；工具调用时按序列做 24h 缓存，
 * 缺失/过期才打东财。序列口径与字段映射固定在 {@link EastmoneyMacroClient}。
 */
public final class MacroAbility implements Ability {

    /** 取数口（单测注入；生产为 EastmoneyMacroClient）。 */
    interface MacroSource {
        List<Point> fetch(String series, int limit) throws Exception;
    }

    private static final Duration CACHE_TTL = Duration.ofHours(24);
    private static final int FETCH_LIMIT = 60;

    private final MacroStore store;
    private final MacroSource source;
    private final BatchReadPool readPool;

    @com.jujin.freeway.ioc.annotation.Inject
    public MacroAbility(MacroStore store, EastmoneyMacroClient client, BatchReadPool readPool) {
        this(store, client == null ? null : client::fetch, readPool);
    }

    /** 单测工厂。 */
    static MacroAbility withSource(MacroStore store, MacroSource source) {
        return new MacroAbility(store, source, null);
    }

    /** 单测工厂：显式注入独立只读池（验证采集事务期间仍可读）。 */
    static MacroAbility withReadPool(MacroStore store, BatchReadPool readPool,
                                     MacroSource source) {
        return new MacroAbility(store, source, readPool);
    }

    private MacroAbility(MacroStore store, MacroSource source, BatchReadPool readPool) {
        this.store = store;
        this.source = source;
        this.readPool = readPool;
    }

    @Override public String id() { return "macro"; }

    @Override public String title() { return "宏观数据"; }

    @Override public String whenToUse() {
        return "用户问 CPI/PPI/PMI/GDP/M2 等宏观数据、需要自上而下判断经济环境时用；"
            + "市场级序列，不按股票。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(getMacroTool());
    }

    private ToolDef getMacroTool() {
        return ToolDef.builder("get_macro")
            .description("**查宏观核心数据时用**（只读，市场级）：CPI/PPI 同比、制造业/非制造业 "
                + "PMI、GDP 累计同比、M2 余额与同环比。给 series 返回最近 periods 期历史；"
                + "省略 series 返回全部序列的最新一期。数据来自东方财富，24h 缓存。")
            .param("series", "string", false,
                "逗号分隔：cpi,ppi,pmi,pmi_nonmanufacturing,gdp,m2（省略=全部最新）")
            .param("periods", "integer", false, "历史期数（默认 12，1–60；仅在指定 series 时生效）")
            .readOnly().timeoutMs(60_000)
            .executor(args -> {
                if (store == null) return "宏观存储未接入";
                var ids = new ArrayList<String>();
                String raw = args != null ? args.getString("series") : null;
                if (raw != null && !raw.isBlank()) {
                    for (String part : raw.split(",")) {
                        String id = part.strip().toLowerCase();
                        if (id.isEmpty()) continue;
                        if (EastmoneyMacroClient.def(id) == null)
                            return "未知宏观序列: " + id + "（可选 "
                                + String.join(",", EastmoneyMacroClient.seriesIds()) + "）";
                        if (!ids.contains(id)) ids.add(id);
                    }
                    if (ids.isEmpty()) return "series 均非法";
                } else {
                    ids.addAll(EastmoneyMacroClient.seriesIds());
                }
                boolean history = raw != null && !raw.isBlank();
                int periods = 12;
                Integer rawPeriods = args != null ? args.getInt("periods") : null;
                if (rawPeriods != null) periods = Math.max(1, Math.min(60, rawPeriods));
                if (!history) periods = 1;

                var degraded = new ArrayList<String>();
                // 读走独立只读池：后台全市场采集在主池持写事务时，freeway 会对其他
                // 线程的共享池查询直接抛 active transaction（2026-12-24 get_macro 缺口）。
                var reader = readPool != null ? readPool.macroStore() : store;
                for (String id : ids) {
                    try {
                        if (!stale(reader, id)) continue;
                    } catch (Exception e) {
                        degraded.add(id + ": 读取缓存状态失败: " + DataUtils.errorMessage(e));
                        continue;
                    }
                    if (source == null) { degraded.add(id + ": 数据源未接入"); continue; }
                    try {
                        var points = source.fetch(id, FETCH_LIMIT);
                        store.upsertAll(points);
                        store.markFetched(id);
                    } catch (Exception e) {
                        degraded.add(id + ": " + DataUtils.errorMessage(e));
                    }
                }

                var seriesOut = new ArrayList<Map<String, Object>>();
                for (String id : ids) {
                    var def = EastmoneyMacroClient.def(id);
                    List<MacroStore.Item> rows;
                    try {
                        rows = reader.query(id, periods);
                    } catch (Exception e) {
                        degraded.add(id + ": 读取本地数据失败: " + DataUtils.errorMessage(e));
                        rows = List.of();
                    }
                    var m = new LinkedHashMap<String, Object>();
                    m.put("id", id);
                    m.put("label", def != null ? def.label() : id);
                    m.put("unit", def != null ? def.unit() : "");
                    var points = new ArrayList<Map<String, Object>>();
                    for (var r : rows) {
                        var p = new LinkedHashMap<String, Object>();
                        p.put("period", r.period());
                        p.put("value", r.value());
                        if (r.yoy() != null) p.put("yoy", r.yoy());
                        if (r.mom() != null) p.put("mom", r.mom());
                        points.add(p);
                    }
                    m.put("points", points);
                    seriesOut.add(m);
                }
                var out = new LinkedHashMap<String, Object>();
                out.put("source", "eastmoney-macro");
                out.put("asOf", TimeUtils.nowCnDateTime().toString());
                out.put("series", seriesOut);
                if (!degraded.isEmpty()) out.put("degraded", degraded);
                return JsonUtils.toJson(out);
            })
            .build();
    }

    private static boolean stale(MacroStore reader, String series) {
        return reader.latestFetched(series)
            .map(ts -> ts.isBefore(Instant.now().minus(CACHE_TTL)))
            .orElse(true);
    }
}
