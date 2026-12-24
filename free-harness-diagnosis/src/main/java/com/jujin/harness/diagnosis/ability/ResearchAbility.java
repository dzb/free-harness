package com.jujin.harness.diagnosis.ability;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.diagnosis.store.ThesisStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.store.CorporateEventStore;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 研究闭环（thesis 账本 + 催化剂日历）。
 *
 * <p>thesis 是结构化研究契约：假设/证据/反证/催化剂/失效条件/目标价/状态；每次保存
 * 追加修订。催化剂日历把 thesis 的日期条目与公司事件（除权除息等）合并成时间线。
 */
public final class ResearchAbility implements Ability {

    interface EventSource { List<CorporateEventStore.CorporateEvent> events(String code); }

    private final ThesisStore theses;
    private final EventSource events;
    private final com.jujin.harness.diagnosis.store.ResearchNoteStore notes;

    @com.jujin.freeway.ioc.annotation.Inject
    public ResearchAbility(ThesisStore theses, CorporateEventStore eventStore,
                           com.jujin.harness.diagnosis.store.ResearchNoteStore notes) {
        this.theses = theses;
        this.notes = notes;
        this.events = eventStore == null ? null : code -> eventStore.events(code, Market.CN);
    }

    /** 兼容旧装配（笔记功能不可用，其余不受影响）。 */
    public ResearchAbility(ThesisStore theses, CorporateEventStore eventStore) {
        this(theses, eventStore, null);
    }

    /** 单测工厂。 */
    static ResearchAbility withSources(ThesisStore theses, EventSource events) {
        return new ResearchAbility(theses, events);
    }

    /** 单测工厂（笔记）。 */
    static ResearchAbility withNotes(ThesisStore theses,
                                     com.jujin.harness.diagnosis.store.ResearchNoteStore notes) {
        return new ResearchAbility(theses, (EventSource) null, notes);
    }

    private ResearchAbility(ThesisStore theses, EventSource events) {
        this.theses = theses;
        this.events = events;
        this.notes = null;
    }

    private ResearchAbility(ThesisStore theses, EventSource events,
                            com.jujin.harness.diagnosis.store.ResearchNoteStore notes) {
        this.theses = theses;
        this.events = events;
        this.notes = notes;
    }

    @Override public String id() { return "research"; }

    @Override public String title() { return "研究闭环"; }

    @Override public String whenToUse() {
        return "沉淀/更新投资论点（假设、证据、反证、催化剂、失效条件、目标价）与查看催化剂日历；"
            + "需要「把观点记下来 / 现在还成不成立 / 未来有哪些催化」时用。";
    }

    /** thesis 与研究笔记是本地可追溯账本（追加修订/笔记），用户要求记录时不再逐次审批。 */
    @Override public boolean autoAllow(String toolName, boolean readOnly) {
        return readOnly || "thesis_save".equals(toolName) || "thesis_close".equals(toolName)
            || "research_note_save".equals(toolName);
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        var out = new ArrayList<ToolDef>();
        out.add(saveTool());
        out.add(queryTool());
        out.add(closeTool());
        out.add(calendarTool());
        out.add(noteSaveTool());
        out.add(noteListTool());
        return List.copyOf(out);
    }

    private ToolDef saveTool() {
        return ToolDef.builder("thesis_save")
            .description("保存/更新一只股票的结构化投资论点（每次保存产生一个修订）。"
                + "字段：标题、论点摘要、假设、证据、反证、催化剂（date+label）、失效条件、目标价、持有周期、状态。"
                + "只写 thesis 账本，不改诊断记录。")
            .param("code", "6 位股票代码")
            .param("title", "string", false, "标题（一句话）")
            .param("thesis", "string", false, "论点摘要")
            .param("assumptions", "array", false, "关键假设（数组）")
            .param("evidence", "array", false, "支持证据（数组）")
            .param("counterEvidence", "array", false, "反证/风险（数组）")
            .param("catalysts", "array", false, "催化剂数组：[{date:'YYYY-MM-DD', label:'...'}]")
            .param("invalidation", "string", false, "失效条件（可观测/可量化）")
            .param("targetPrice", "string", false, "目标价（数字/区间）")
            .param("horizon", "string", false, "持有周期（如 3-6 个月）")
            .param("status", "string", false, "active|invalidated|closed（默认 active）")
            .timeoutMs(10_000)
            .executor(args -> {
                String code = com.jujin.harness.market.DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                if (theses == null) return "thesis 存储未接入";
                var fields = new LinkedHashMap<String, Object>();
                fields.put("code", code);
                putIf(fields, args, "title");
                putIf(fields, args, "thesis");
                putIf(fields, args, "invalidation");
                putIf(fields, args, "targetPrice");
                putIf(fields, args, "horizon");
                putIf(fields, args, "status");
                putArray(fields, args, "assumptions");
                putArray(fields, args, "evidence");
                putArray(fields, args, "counterEvidence");
                putCatalysts(fields, args);
                try {
                    return JsonUtils.toJson(theses.save(fields));
                } catch (Exception e) {
                    return "thesis 保存失败: " + e.getMessage();
                }
            })
            .build();
    }

    /**
     * thesis 查询 — 给 code 读单只最新修订，不给 code 列全部（可按状态过滤）。
     * 原来 get/list 两个工具对模型是同一意图的两种参数形态，合并减少一次选择。
     */
    private ToolDef queryTool() {
        return ToolDef.builder("thesis_query")
            .description("查询 thesis（只读）：给 code 返回该股最新修订（含修订号、状态、"
                + "催化剂与失效条件）；不给 code 则列全部最新版本（可按状态过滤）。")
            .param("code", "string", false, "6 位股票代码（省略=列表）")
            .param("status", "string", false, "active|invalidated|closed（仅列表模式）")
            .param("limit", "integer", false, "列表条数（默认 20，上限 100）")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (theses == null) return "thesis 存储未接入";
                String rawCode = args != null ? args.getString("code") : null;
                if (rawCode != null && !rawCode.isBlank()) {
                    String code = com.jujin.harness.market.DataUtils.codeArg(args);
                    if (code == null) return "非法股票代码: " + rawCode;
                    var m = theses.latest(code);
                    return m.map(JsonUtils::toJson)
                        .orElse("无该股 thesis（可用 thesis_save 建立）: " + code);
                }
                String status = args != null ? args.getString("status") : null;
                int limit = 20;
                Integer rawLimit = args != null ? args.getInt("limit") : null;
                if (rawLimit != null) limit = Math.max(1, Math.min(100, rawLimit));
                var all = theses.latestAll(200);
                var out = new ArrayList<Map<String, Object>>();
                for (var m : all) {
                    if (status != null && !status.isBlank()
                        && !status.strip().equalsIgnoreCase(String.valueOf(m.get("status")))) continue;
                    out.add(m);
                    if (out.size() >= limit) break;
                }
                return JsonUtils.toJson(Map.of("count", out.size(), "theses", out));
            })
            .build();
    }

    private ToolDef closeTool() {
        return ToolDef.builder("thesis_close")
            .description("结案/判无效一只股票的 thesis：追加状态与结论说明（不改历史修订）。")
            .param("code", "6 位股票代码")
            .param("status", "string", false, "closed（默认）|invalidated")
            .param("outcome", "string", false, "结案说明（结果/原因）")
            .timeoutMs(10_000)
            .executor(args -> {
                String code = com.jujin.harness.market.DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                if (theses == null) return "thesis 存储未接入";
                String status = args != null ? args.getString("status") : null;
                String outcome = args != null ? args.getString("outcome") : null;
                try {
                    return JsonUtils.toJson(theses.close(code, status, outcome));
                } catch (Exception e) {
                    return e.getMessage();
                }
            })
            .build();
    }

    private ToolDef calendarTool() {
        return ToolDef.builder("get_catalyst_calendar")
            .description("未来 N 天的催化剂日历（只读）：合并 thesis 中登记的催化剂与公司事件"
                + "（除权除息/送转/配股）。给定 code 只看该股，省略则看全部 thesis。")
            .param("code", "string", false, "6 位股票代码（省略=全部 thesis）")
            .param("days", "integer", false, "未来天数（默认 30，上限 180）")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                if (theses == null) return "thesis 存储未接入";
                int days = 30;
                Integer raw = args != null ? args.getInt("days") : null;
                if (raw != null) days = Math.max(1, Math.min(180, raw));
                String rawCode = args != null ? args.getString("code") : null;
                String code = rawCode != null && !rawCode.isBlank()
                    ? com.jujin.harness.market.DataUtils.codeArg(args) : null;
                if (rawCode != null && !rawCode.isBlank() && code == null) return "非法股票代码: " + rawCode;
                var today = TimeUtils.nowCn();
                var until = today.plusDays(days);
                var entries = new ArrayList<Map<String, Object>>();

                List<Map<String, Object>> thesesInScope;
                if (code != null) {
                    var one = theses.latest(code);
                    thesesInScope = one.map(List::of).orElse(List.of());
                } else {
                    thesesInScope = theses.latestAll(200);
                }
                for (var t : thesesInScope) {
                    Object cat = t.get("catalysts");
                    if (!(cat instanceof List<?> list)) continue;
                    for (Object o : list) {
                        if (!(o instanceof Map<?, ?> m)) continue;
                        LocalDate d = parseDate(m.get("date"));
                        if (d == null || d.isBefore(today) || d.isAfter(until)) continue;
                        var e = new LinkedHashMap<String, Object>();
                        e.put("date", d.toString());
                        e.put("type", "thesis");
                        e.put("code", t.get("code"));
                        e.put("label", m.get("label") != null ? m.get("label") : t.get("title"));
                        entries.add(e);
                    }
                }

                if (code != null && events != null) {
                    var evs = events.events(code);
                    if (evs != null) for (var ev : evs) {
                        LocalDate d = ev.exDate();
                        if (d == null || d.isBefore(today) || d.isAfter(until)) continue;
                        var e = new LinkedHashMap<String, Object>();
                        e.put("date", d.toString());
                        e.put("type", "corporate");
                        e.put("code", code);
                        e.put("label", "除权除息: 每股分红 " + ev.dividendPerShare().toPlainString()
                            + " / 送转 " + ev.perShareBonus().toPlainString());
                        entries.add(e);
                    }
                }

                entries.sort(Comparator.comparing(
                    (Map<String, Object> m) -> String.valueOf(m.get("date"))));
                var capped = entries.size() <= 50 ? entries : entries.subList(0, 50);
                return JsonUtils.toJson(Map.of("days", days, "count", capped.size(), "entries", capped));
            })
            .build();
    }

    private ToolDef noteSaveTool() {
        return ToolDef.builder("research_note_save")
            .description("记一条研究笔记（自由文本，append-only）：当天看到的事实、判断、待验证问题。"
                + "可挂股票代码/标题/标签；与结构化 thesis 互补——thesis 记论点，笔记记过程。")
            .param("text", "笔记正文（必填）")
            .param("code", "string", false, "6 位股票代码（可选）")
            .param("title", "string", false, "短标题（可选）")
            .param("tags", "array", false, "标签数组（可选）")
            .timeoutMs(5_000)
            .executor(args -> {
                if (notes == null) return "研究笔记存储未接入";
                String text = args != null ? args.getString("text") : null;
                if (text == null || text.isBlank()) return "text 参数缺失";
                String code = args != null ? args.getString("code") : null;
                String normCode = null;
                if (code != null && !code.isBlank()) {
                    normCode = com.jujin.harness.market.DataUtils.codeArg(args);
                    if (normCode == null) return "非法股票代码: " + code;
                }
                var tags = new ArrayList<String>();
                var arr = args != null ? args.getArray("tags") : null;
                if (arr != null) {
                    for (int i = 0; i < arr.size(); i++) {
                        String t = arr.getString(i);
                        if (t != null && !t.isBlank()) tags.add(t.strip());
                    }
                }
                try {
                    return JsonUtils.toJson(notes.append(normCode,
                        args != null ? args.getString("title") : null, text, tags));
                } catch (Exception e) {
                    return "笔记保存失败: " + e.getMessage();
                }
            })
            .build();
    }

    private ToolDef noteListTool() {
        return ToolDef.builder("research_note_list")
            .description("读取最近的研究笔记（新→旧），可按股票过滤。用于复盘「当时怎么想的」。")
            .param("code", "string", false, "6 位股票代码（省略=全部）")
            .param("limit", "integer", false, "条数（默认 10，上限 50）")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (notes == null) return "研究笔记存储未接入";
                int limit = 10;
                Integer raw = args != null ? args.getInt("limit") : null;
                if (raw != null) limit = Math.max(1, Math.min(50, raw));
                String code = null;
                String rawCode = args != null ? args.getString("code") : null;
                if (rawCode != null && !rawCode.isBlank()) {
                    code = com.jujin.harness.market.DataUtils.codeArg(args);
                    if (code == null) return "非法股票代码: " + rawCode;
                }
                var list = notes.recent(limit, code);
                return JsonUtils.toJson(Map.of("count", list.size(), "notes", list));
            })
            .build();
    }

    private static void putIf(Map<String, Object> fields, JsonObject args, String key) {
        if (args == null) return;
        String v = args.getString(key);
        if (v != null && !v.isBlank()) fields.put(key, v.strip());
    }

    private static void putArray(Map<String, Object> fields, JsonObject args, String key) {
        if (args == null) return;
        var arr = args.getArray(key);
        if (arr == null) return;
        var list = new ArrayList<String>();
        for (int i = 0; i < arr.size(); i++) {
            String v = arr.getString(i);
            if (v != null && !v.isBlank()) list.add(v.strip());
        }
        fields.put(key, list);
    }

    private static void putCatalysts(Map<String, Object> fields, JsonObject args) {
        if (args == null) return;
        var arr = args.getArray("catalysts");
        if (arr == null) return;
        var list = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < arr.size(); i++) {
            var o = arr.getObject(i);
            if (o == null) continue;
            String date = o.getString("date");
            String label = o.getString("label");
            if (date == null || date.isBlank()) continue;
            var m = new LinkedHashMap<String, Object>();
            m.put("date", date.strip());
            m.put("label", label != null ? label.strip() : "");
            list.add(m);
        }
        fields.put("catalysts", list);
    }

    private static LocalDate parseDate(Object v) {
        try { return v != null ? LocalDate.parse(String.valueOf(v)) : null; }
        catch (Exception e) { return null; }
    }
}
