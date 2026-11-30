package com.jujin.harness.app.research;

import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.diagnosis.store.JsonlDiagnosisStore;
import com.jujin.harness.diagnosis.store.ResearchNoteStore;
import com.jujin.harness.diagnosis.store.ThesisStore;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.StockQuote;
import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.service.QuoteService;
import com.jujin.harness.market.store.AccountStore;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 研究简报 — 把分散在自选、诊断、thesis、笔记里的状态合成一份可读的"今天该看什么"。
 *
 * <p>这是研究闭环的收口件：thesis 记论点、笔记记过程、诊断记引擎结论、自选记关注语境；
 * 简报只做汇总与排序（不生成新结论），让每天的研究从"翻四个地方"变成"读一页"。
 *
 * <p>全部只读；行情取不到时如实标注，其余部分照常输出（部分可用优于整体失败）。
 */
public final class BriefAbility implements Ability {

    interface WatchSource { List<AccountStore.WatchItem> items(String accountId); }
    interface QuoteSource { Map<String, StockQuote> quotes(List<String> codes) throws Exception; }
    interface DiagnosisSource { List<Map<String, Object>> recent(String code, int limit); }
    interface ThesisSource { List<Map<String, Object>> latestAll(int limit); }
    interface NoteSource { List<Map<String, Object>> recent(int limit); }

    private final WatchSource watch;
    private final QuoteSource quotes;
    private final DiagnosisSource diagnoses;
    private final ThesisSource theses;
    private final NoteSource notes;
    private final ReportStore reports;

    @com.jujin.freeway.ioc.annotation.Inject
    public BriefAbility(AccountStore accounts, QuoteService quoteService,
                        JsonlDiagnosisStore diagnosisStore, ThesisStore thesisStore,
                        ResearchNoteStore noteStore, ReportStore reportStore) {
        this.watch = accounts == null ? null : accounts::watchlistItems;
        this.quotes = quoteService == null ? null : quoteService::snapshotBatch;
        this.diagnoses = diagnosisStore == null ? null : diagnosisStore::query;
        this.theses = thesisStore == null ? null : thesisStore::latestAll;
        this.notes = noteStore == null ? null : (limit -> noteStore.recent(limit, null));
        this.reports = reportStore;
    }

    /** 兼容旧装配（无报告导出）。 */
    public BriefAbility(AccountStore accounts, QuoteService quoteService,
                        JsonlDiagnosisStore diagnosisStore, ThesisStore thesisStore,
                        ResearchNoteStore noteStore) {
        this(accounts, quoteService, diagnosisStore, thesisStore, noteStore, null);
    }

    /** 单测工厂。 */
    static BriefAbility withSources(WatchSource watch, QuoteSource quotes,
                                    DiagnosisSource diagnoses, ThesisSource theses,
                                    NoteSource notes) {
        return new BriefAbility(watch, quotes, diagnoses, theses, notes, null);
    }

    /** 单测工厂（带报告导出）。 */
    static BriefAbility withReports(WatchSource watch, QuoteSource quotes,
                                    DiagnosisSource diagnoses, ThesisSource theses,
                                    NoteSource notes, ReportStore reports) {
        return new BriefAbility(watch, quotes, diagnoses, theses, notes, reports);
    }

    private BriefAbility(WatchSource watch, QuoteSource quotes, DiagnosisSource diagnoses,
                         ThesisSource theses, NoteSource notes, ReportStore reports) {
        this.watch = watch;
        this.quotes = quotes;
        this.diagnoses = diagnoses;
        this.theses = theses;
        this.notes = notes;
        this.reports = reports;
    }

    /** 导出报告只写用户数据目录，属低风险本地写——与自选/预警同类，免二次确认。 */
    @Override
    public boolean autoAllow(String toolName, boolean readOnly) {
        return readOnly || "export_research_report".equals(toolName);
    }

    @Override public String id() { return "brief"; }

    @Override public String title() { return "研究简报"; }

    @Override public String whenToUse() {
        return "把自选语境、最近诊断、开放 thesis 与近期笔记合成一页简报；"
            + "用户问「今天有什么要看的 / 帮我复盘一下 / 自选什么情况」时用。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(briefTool(run), exportTool());
    }

    private ToolDef exportTool() {
        return ToolDef.builder("export_research_report")
            .description("把研究结论导出成 Markdown 报告（落用户数据目录 outputs/reports/，"
                + "返回下载地址 /api/reports/{id}）。适合把简报、thesis 复盘或一段分析定稿留存/分享；"
                + "只支持 Markdown，不做 PDF 渲染。")
            .param("title", "报告标题")
            .param("markdown", "报告正文（Markdown）")
            .param("code", "string", false, "关联股票代码（可选，仅用于文件名）")
            .timeoutMs(10_000)
            .executor(args -> {
                if (reports == null) return "报告存储未接入";
                String title = args != null ? args.getString("title") : null;
                String markdown = args != null ? args.getString("markdown") : null;
                if (title == null || title.isBlank()) return "title 参数缺失";
                if (markdown == null || markdown.isBlank()) return "markdown 参数缺失";
                String code = args.getString("code");
                if (code != null && !code.isBlank() && !code.strip().matches("\\d{6}"))
                    return "code 非法（需 6 位）: " + code;
                try {
                    return com.jujin.freeway.commons.json.JsonUtils.toJson(
                        reports.save(code != null ? code.strip() : null, title, markdown));
                } catch (Exception e) {
                    return "导出失败: " + e.getMessage();
                }
            })
            .build();
    }

    private ToolDef briefTool(Bindings run) {
        return ToolDef.builder("get_research_brief")
            .description("生成研究简报（只读）：自选股+关注语境+实时涨跌、最近一次诊断、"
                + "开放中的 thesis、近期催化（未来 30 天）与最近研究笔记。"
                + "不给 codes 时用当前账户自选（最多 20 只）。")
            .param("codes", "string", false, "逗号分隔的代码（省略=账户自选）")
            .param("days", "integer", false, "诊断回看天数（默认 7，上限 60）")
            .param("noteLimit", "integer", false, "简报里附带的笔记条数（默认 5，上限 20）")
            .readOnly().timeoutMs(30_000)
            .executor(args -> {
                String account = run != null ? run.get("account", String.class) : null;
                if (account == null || account.isBlank()) account = AccountStore.DEFAULT_ID;
                int days = intArg(args, "days", 7, 1, 60);
                int noteLimit = intArg(args, "noteLimit", 5, 0, 20);

                var items = new LinkedHashMap<String, AccountStore.WatchItem>();
                if (watch != null) {
                    try {
                        for (var it : watch.items(account)) items.put(it.code(), it);
                    } catch (Exception ignored) { }
                }
                var scope = new ArrayList<String>();
                String rawCodes = args != null ? args.getString("codes") : null;
                if (rawCodes != null && !rawCodes.isBlank()) {
                    for (String part : rawCodes.split(",")) {
                        String c = TickerNormalizer.normalize(part.trim(), Market.CN);
                        if (!c.isEmpty() && !scope.contains(c)) scope.add(c);
                    }
                    if (scope.isEmpty()) return "codes 均非法（需 6 位 A 股代码）";
                } else {
                    scope.addAll(items.keySet());
                }
                if (scope.isEmpty()) return "自选为空，且未指定 codes——先用 watchlist_add 加入关注标的";
                if (scope.size() > 20) scope = new ArrayList<>(scope.subList(0, 20));

                var sb = new StringBuilder("# 研究简报 ").append(TimeUtils.nowCn()).append('\n');
                sb.append("范围: ").append(scope.size()).append(" 只（")
                  .append(rawCodes != null && !rawCodes.isBlank() ? "指定代码" : "账户自选")
                  .append("）\n");

                appendQuotes(sb, scope, items);
                appendDiagnoses(sb, scope, days);
                appendTheses(sb, scope, items);
                appendNotes(sb, scope, noteLimit);
                return sb.toString();
            })
            .build();
    }

    private void appendQuotes(StringBuilder sb, List<String> scope,
                              Map<String, AccountStore.WatchItem> items) {
        sb.append("\n## 自选与行情\n");
        Map<String, StockQuote> qs = null;
        String quoteError = null;
        if (quotes != null) {
            try {
                qs = quotes.quotes(scope);
            } catch (Exception e) {
                quoteError = e.getMessage();
            }
        }
        if (qs == null) {
            sb.append("（行情暂不可用").append(quoteError != null ? ": " + quoteError : "").append("）\n");
        }
        for (String code : scope) {
            var it = items.get(code);
            var q = qs != null ? qs.get(code) : null;
            sb.append("- ").append(code);
            if (q != null && q.name() != null) sb.append(' ').append(q.name());
            else if (it != null && !it.code().isBlank()) { /* 名称由行情提供 */ }
            if (q != null && q.curPrice() != null) {
                sb.append(" ").append(q.curPrice());
                var chg = q.changePctComputed();
                if (chg != null) sb.append(" (").append(chg).append("%)");
            } else if (qs != null) {
                sb.append("（无行情）");
            }
            sb.append('\n');
            if (it != null && !it.note().isBlank())
                sb.append("  - 关注: ").append(it.note()).append('\n');
            if (it != null && !it.trigger().isBlank())
                sb.append("  - 触发: ").append(it.trigger()).append('\n');
        }
    }

    private void appendDiagnoses(StringBuilder sb, List<String> scope, int days) {
        sb.append("\n## 最近诊断（").append(days).append(" 天内）\n");
        if (diagnoses == null) { sb.append("（诊断库不可用）\n"); return; }
        LocalDate cutoff = TimeUtils.nowCn().minusDays(days);
        boolean any = false;
        for (String code : scope) {
            Map<String, Object> latest = null;
            try {
                var rows = diagnoses.recent(code, 1);
                if (rows != null && !rows.isEmpty()) latest = rows.get(0);
            } catch (Exception ignored) { }
            if (latest == null) continue;
            if (!withinDays(latest.get("date"), cutoff)) continue;
            any = true;
            sb.append("- ").append(code).append(' ').append(str(latest.get("date")))
              .append(' ').append(str(latest.get("decision")));
            Object conf = latest.get("confidence");
            if (conf != null) sb.append("（信心 ").append(conf).append("）");
            String key = str(latest.get("keyFactor"));
            if (key != null && !key.isBlank()) sb.append(" — ").append(truncate(key, 80));
            sb.append('\n');
        }
        if (!any) sb.append("（范围内没有近期诊断——需要新结论用 run_diagnosis）\n");
    }

    private void appendTheses(StringBuilder sb, List<String> scope,
                              Map<String, AccountStore.WatchItem> items) {
        sb.append("\n## 开放中的论点\n");
        if (theses == null) { sb.append("（thesis 库不可用）\n"); return; }
        List<Map<String, Object>> all;
        try {
            all = theses.latestAll(200);
        } catch (Exception e) {
            sb.append("（读取失败: ").append(e.getMessage()).append("）\n");
            return;
        }
        var scopeSet = new java.util.HashSet<>(scope);
        var today = TimeUtils.nowCn();
        var until = today.plusDays(30);
        int shown = 0;
        var catalysts = new ArrayList<String>();
        for (var t : all) {
            String code = str(t.get("code"));
            if (code == null || !scopeSet.contains(code)) continue;
            if (!"active".equalsIgnoreCase(str(t.get("status")))) continue;
            shown++;
            sb.append("- ").append(code);
            String title = str(t.get("title"));
            if (title != null && !title.isBlank()) sb.append(' ').append(title);
            String target = str(t.get("targetPrice"));
            if (target != null && !target.isBlank()) sb.append("，目标 ").append(target);
            String horizon = str(t.get("horizon"));
            if (horizon != null && !horizon.isBlank()) sb.append("，周期 ").append(horizon);
            sb.append('\n');
            Object cat = t.get("catalysts");
            if (cat instanceof List<?> list) {
                for (Object o : list) {
                    if (!(o instanceof Map<?, ?> m)) continue;
                    LocalDate d = parseDate(m.get("date"));
                    if (d == null || d.isBefore(today) || d.isAfter(until)) continue;
                    catalysts.add("- " + d + " " + code + " " + str(m.get("label")));
                }
            }
        }
        if (shown == 0) sb.append("（范围内没有 active 论点——可用 thesis_save 建立）\n");
        sb.append("\n## 未来 30 天催化\n");
        if (catalysts.isEmpty()) sb.append("（无）\n");
        else catalysts.stream().distinct().limit(15).forEach(c -> sb.append(c).append('\n'));
    }

    private void appendNotes(StringBuilder sb, List<String> scope, int noteLimit) {
        if (noteLimit <= 0 || notes == null) return;
        sb.append("\n## 最近研究笔记\n");
        List<Map<String, Object>> recent;
        try {
            recent = notes.recent(Math.max(noteLimit * 4, 20));
        } catch (Exception e) {
            sb.append("（读取失败: ").append(e.getMessage()).append("）\n");
            return;
        }
        var scopeSet = new java.util.HashSet<>(scope);
        int shown = 0;
        for (var n : recent) {
            String code = str(n.get("code"));
            if (code != null && !code.isBlank() && !scopeSet.contains(code)) continue;
            sb.append("- ").append(str(n.get("ts")));
            if (code != null && !code.isBlank()) sb.append(" [").append(code).append(']');
            String title = str(n.get("title"));
            if (title != null && !title.isBlank()) sb.append(' ').append(title);
            sb.append(" — ").append(truncate(str(n.get("text")), 160)).append('\n');
            if (++shown >= noteLimit) break;
        }
        if (shown == 0) sb.append("（范围内无笔记——可用 research_note_save 记录）\n");
    }

    private static boolean withinDays(Object date, LocalDate cutoff) {
        LocalDate d = parseDate(date);
        return d == null || !d.isBefore(cutoff);
    }

    private static LocalDate parseDate(Object v) {
        if (v == null) return null;
        try { return LocalDate.parse(String.valueOf(v).substring(0, 10)); }
        catch (Exception e) { return null; }
    }

    private static int intArg(com.jujin.freeway.commons.json.JsonObject args, String key,
                              int def, int min, int max) {
        Integer v = args != null ? args.getInt(key) : null;
        return v == null ? def : Math.max(min, Math.min(max, v));
    }

    private static String str(Object v) { return v != null ? String.valueOf(v) : null; }

    private static String truncate(String s, int n) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').strip();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }
}
