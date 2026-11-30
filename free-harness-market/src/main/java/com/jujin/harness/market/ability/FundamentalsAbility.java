package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.DataUtils;
import com.jujin.harness.market.IndexCode;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.cache.AnnouncementsCache;
import com.jujin.harness.market.cache.ConsensusCache;
import com.jujin.harness.market.store.CorporateEventStore;
import com.jujin.harness.market.store.FinDataEntity;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.IndexKLineStore;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 基本面与事件（只读）——把已有的本地数据域开成模型可直接读的工具：
 * 财报三表摘要、一致预期、公告、公司事件、指数行情。
 *
 * <p>全部走本地库/缓存（毫秒级、离线可用）；没有数据时如实说"本地未缓存"并指向
 * ensure_data/采集，不现场打源。数据面补全后这些工具即可支撑"看事实→做判断"的
 * 研究流程，而不必先跑一次完整诊断。
 */
public final class FundamentalsAbility implements Ability {

    interface FundamentalsSource { List<FinDataEntity> rows(String code); }
    interface ConsensusSource {
        List<String> recent(String code, LocalDate asOf);
        Optional<LocalDate> latest(String code);
    }
    interface AnnouncementSource {
        List<String> recent(String code, LocalDate asOf);
        Optional<LocalDate> latest(String code);
    }
    interface EventSource { List<CorporateEventStore.CorporateEvent> events(String code); }
    interface IndexSource { List<KLineBar> bars(String code, LocalDate from, LocalDate to); }

    private final FundamentalsSource fundamentals;
    private final ConsensusSource consensus;
    private final AnnouncementSource announcements;
    private final EventSource events;
    private final IndexSource index;

    @com.jujin.freeway.ioc.annotation.Inject
    public FundamentalsAbility(FundamentalsStore fundamentalsStore,
                               ConsensusCache consensusCache,
                               AnnouncementsCache announcementsCache,
                               CorporateEventStore eventStore,
                               IndexKLineStore indexStore) {
        this.fundamentals = fundamentalsStore == null ? null : fundamentalsStore::queryRows;
        this.consensus = consensusCache == null ? null : new ConsensusSource() {
            @Override public List<String> recent(String code, LocalDate asOf) {
                return consensusCache.query(code, asOf);
            }
            @Override public Optional<LocalDate> latest(String code) {
                return consensusCache.latestDate(code);
            }
        };
        this.announcements = announcementsCache == null ? null : new AnnouncementSource() {
            @Override public List<String> recent(String code, LocalDate asOf) {
                return announcementsCache.query(code, asOf);
            }
            @Override public Optional<LocalDate> latest(String code) {
                return announcementsCache.latestDate(code);
            }
        };
        this.events = eventStore == null ? null : code -> eventStore.events(code, Market.CN);
        this.index = indexStore == null ? null : indexStore::query;
    }

    /** 单测工厂。 */
    static FundamentalsAbility withSources(FundamentalsSource f, ConsensusSource c,
                                           AnnouncementSource a, EventSource e, IndexSource i) {
        return new FundamentalsAbility(f, c, a, e, i);
    }

    private FundamentalsAbility(FundamentalsSource f, ConsensusSource c,
                                AnnouncementSource a, EventSource e, IndexSource i) {
        this.fundamentals = f;
        this.consensus = c;
        this.announcements = a;
        this.events = e;
        this.index = i;
    }

    @Override public String id() { return "fundamentals"; }

    @Override public String title() { return "基本面与事件"; }

    @Override public String whenToUse() {
        return "查基本面事实与事件：财报摘要（营收/净利/ROE/现金流）、一致预期、公告、"
            + "分红送转/解禁等公司事件、指数行情。只读本地库；没有数据时用 ensure_data 补齐。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        var out = new ArrayList<ToolDef>();
        out.add(getFinancialsTool());
        out.add(compareFinancialsTool());
        out.add(getConsensusTool());
        out.add(searchAnnouncementsTool());
        out.add(getCorporateEventsTool());
        out.add(getIndexQuoteTool());
        return List.copyOf(out);
    }

    private ToolDef getFinancialsTool() {
        return ToolDef.builder("get_financials")
            .description("**查一只股票的财报事实时用**（只读）：最近 N 个季度的营收/净利/ROE/EPS/"
                + "毛利率/净利率/负债率/同比与每股经营现金流。数据来自本地 fin_data；"
                + "为空时先 ensure_data 或等采集，不要编造。")
            .param("code", "6 位股票代码")
            .param("quarters", "integer", false, "返回最近几个季度（默认 6，上限 12）")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                String code = DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                if (fundamentals == null) return "财报存储未接入";
                int n = 6;
                Integer raw = args != null ? args.getInt("quarters") : null;
                if (raw != null) n = Math.max(1, Math.min(12, raw));
                var rows = fundamentals.rows(code);
                if (rows == null || rows.isEmpty()) return "本地无该码财报数据（可先 ensure_data 补齐 fundamentals）";
                int from = Math.max(0, rows.size() - n);
                var list = new ArrayList<Map<String, Object>>();
                for (int i = from; i < rows.size(); i++) {
                    var r = rows.get(i);
                    var m = new LinkedHashMap<String, Object>();
                    m.put("reportDate", r.reportDate() != null ? r.reportDate().toString() : null);
                    m.put("revenue", num(r.revenue()));
                    m.put("netProfit", num(r.netProfit()));
                    m.put("roe", num(r.roe()));
                    m.put("eps", num(r.eps()));
                    m.put("revenueYoy", num(r.revenueYoy()));
                    m.put("profitYoy", num(r.profitYoy()));
                    m.put("grossMargin", num(r.grossMargin()));
                    m.put("netMargin", num(r.netMargin()));
                    m.put("debtRatio", num(r.debtRatio()));
                    m.put("opCfPs", num(r.opCfPs()));
                    list.add(m);
                }
                return JsonUtils.toJson(Map.of("code", code, "count", list.size(), "quarters", list));
            })
            .build();
    }

    /**
     * 同业财务矩阵 — 2–5 只股票的最新财报并排对比。
     *
     * <p>只呈现事实（营收/利润/同比/利润率/ROE/负债率/现金流），不做排序结论：
     * 报告期不一致时明确告警（Q1 与年报混排没有可比性），由模型决定怎么解读。
     */
    private ToolDef compareFinancialsTool() {
        return ToolDef.builder("compare_financials")
            .description("**横向比较 2–5 只股票的最新财报时用**（只读）：营收/净利/同比/毛利率/"
                + "净利率/ROE/负债率/每股经营现金流，并排成矩阵。数据来自本地 fin_data；"
                + "报告期不一致会标注（跨期比较不可直接下结论）。")
            .param("codes", "2–5 个 6 位代码，逗号分隔（如 600519,000858）")
            .param("quarters", "integer", false, "每只保留的季度数（默认 4，上限 8；矩阵取最新一期）")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                if (fundamentals == null) return "财报存储未接入";
                String raw = args != null ? args.getString("codes") : null;
                if (raw == null || raw.isBlank()) return "codes 参数缺失（2–5 个代码，逗号分隔）";
                var codes = new ArrayList<String>();
                for (String part : raw.split(",")) {
                    String c = part.trim();
                    if (c.isEmpty()) continue;
                    if (!codes.contains(c)) codes.add(c);
                }
                if (codes.size() < 2 || codes.size() > 5)
                    return "需要 2–5 只股票（收到 " + codes.size() + " 只）";
                int n = 4;
                Integer q = args != null ? args.getInt("quarters") : null;
                if (q != null) n = Math.max(1, Math.min(8, q));

                var latest = new LinkedHashMap<String, FinDataEntity>();
                var history = new LinkedHashMap<String, List<FinDataEntity>>();
                var missing = new ArrayList<String>();
                for (String code : codes) {
                    var rows = fundamentals.rows(code);
                    if (rows == null || rows.isEmpty()) { missing.add(code); continue; }
                    int from = Math.max(0, rows.size() - n);
                    var tail = new ArrayList<>(rows.subList(from, rows.size()));
                    history.put(code, tail);
                    latest.put(code, tail.get(tail.size() - 1));
                }
                if (latest.isEmpty())
                    return "本地无这些代码的财报数据（可先 ensure_data 补齐 fundamentals）: "
                        + String.join(", ", missing);

                var dates = latest.values().stream()
                    .map(FinDataEntity::reportDate).filter(java.util.Objects::nonNull)
                    .map(LocalDate::toString).distinct().toList();
                var sb = new StringBuilder("## 同业财务对比（最新一期）\n");
                if (dates.size() == 1) {
                    sb.append("报告期: ").append(dates.get(0)).append('\n');
                } else {
                    sb.append("⚠️ 报告期不一致: ").append(String.join(" / ", dates))
                      .append("——跨期数字不可直接比较，先确认口径。\n");
                }
                if (!missing.isEmpty())
                    sb.append("无本地数据: ").append(String.join(", ", missing)).append('\n');
                sb.append('\n');

                var shown = codes.stream().filter(latest::containsKey).toList();
                sb.append("| 指标 | ").append(String.join(" | ", shown)).append(" |\n");
                sb.append("|---|").append("---|".repeat(shown.size())).append("\n");
                row(sb, "报告期", shown, latest, r -> str(r.reportDate()));
                row(sb, "营收(亿)", shown, latest, r -> yi(r.revenue()));
                row(sb, "净利(亿)", shown, latest, r -> yi(r.netProfit()));
                row(sb, "营收同比", shown, latest, r -> pct(r.revenueYoy()));
                row(sb, "净利同比", shown, latest, r -> pct(r.profitYoy()));
                row(sb, "毛利率", shown, latest, r -> pct(r.grossMargin()));
                row(sb, "净利率", shown, latest, r -> pct(r.netMargin()));
                row(sb, "ROE", shown, latest, r -> pct(r.roe()));
                row(sb, "负债率", shown, latest, r -> pct(r.debtRatio()));
                row(sb, "每股经营现金流", shown, latest, r -> str(r.opCfPs()));

                // 近 N 期营收同比趋势（一行一只，便于看加速/减速）
                sb.append("\n### 近 ").append(n).append(" 期营收同比\n");
                for (String code : shown) {
                    var tail = history.get(code);
                    var pts = new ArrayList<String>();
                    for (var r : tail) {
                        pts.add((r.reportDate() != null ? r.reportDate() : "?") + " " + pct(r.revenueYoy()));
                    }
                    sb.append("- ").append(code).append(": ").append(String.join(" → ", pts)).append('\n');
                }
                return sb.toString();
            })
            .build();
    }

    private static void row(StringBuilder sb, String label, List<String> codes,
                            Map<String, FinDataEntity> latest,
                            java.util.function.Function<FinDataEntity, String> f) {
        sb.append("| ").append(label).append(" |");
        for (String c : codes) sb.append(' ').append(f.apply(latest.get(c))).append(" |");
        sb.append('\n');
    }

    private static String str(Object v) {
        return v != null ? String.valueOf(v) : "—";
    }

    /** 元 → 亿元（保留两位）。 */
    private static String yi(BigDecimal v) {
        if (v == null) return "—";
        return v.divide(BigDecimal.valueOf(100_000_000), 2, RoundingMode.HALF_UP).toPlainString();
    }

    /** 百分比列：源数据已是百分数（如 12.3 表示 12.3%）。 */
    private static String pct(BigDecimal v) {
        return v == null ? "—" : v.stripTrailingZeros().toPlainString() + "%";
    }

    private ToolDef getConsensusTool() {
        return ToolDef.builder("get_consensus")
            .description("**查卖方一致预期时用**（只读）：各财年分析师数量与 EPS/PE/PEG 均值区间。"
                + "数据来自本地缓存（诊断/采集时写入）；为空时说明本地未缓存。")
            .param("code", "6 位股票代码")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                String code = DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                if (consensus == null) return "一致预期缓存未接入";
                var lines = consensus.recent(code, TimeUtils.nowCn());
                if (lines == null || lines.isEmpty()) return "本地无该码一致预期缓存（诊断/采集后才会有）";
                String asOf = consensus.latest(code).map(LocalDate::toString).orElse("—");
                return "一致预期（截至 " + asOf + "）:\n" + String.join("\n", cap(lines, 20));
            })
            .build();
    }

    private ToolDef searchAnnouncementsTool() {
        return ToolDef.builder("search_announcements")
            .description("**查公司公告时用**（只读）：检索本地缓存的公告标题/摘要，可按关键词过滤。"
                + "数据来自巨潮等披露源；为空时说明本地未缓存。")
            .param("code", "6 位股票代码")
            .param("query", "string", false, "关键词（标题/摘要包含匹配；省略则返回最近公告）")
            .param("limit", "integer", false, "返回条数（默认 10，上限 30）")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                String code = DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                if (announcements == null) return "公告缓存未接入";
                int limit = 10;
                Integer raw = args != null ? args.getInt("limit") : null;
                if (raw != null) limit = Math.max(1, Math.min(30, raw));
                String q = args != null ? args.getString("query") : null;
                var lines = announcements.recent(code, TimeUtils.nowCn());
                if (lines == null || lines.isEmpty()) return "本地无该码公告缓存（采集后才会有）";
                var hits = new ArrayList<String>();
                for (String line : lines) {
                    if (q == null || q.isBlank() || line.toLowerCase().contains(q.strip().toLowerCase())) {
                        hits.add(line);
                    }
                    if (hits.size() >= limit) break;
                }
                if (hits.isEmpty()) return "公告缓存中无匹配: " + q;
                String asOf = announcements.latest(code).map(LocalDate::toString).orElse("—");
                return "公告（截至 " + asOf + "，共 " + hits.size() + " 条）:\n" + String.join("\n", hits);
            })
            .build();
    }

    private ToolDef getCorporateEventsTool() {
        return ToolDef.builder("get_corporate_events")
            .description("**查除权除息/送转/配股事件时用**（只读）：日期、每股分红、每股送转、配股比例与价格、来源。"
                + "可用于解释复权因子跳变或构建分红日历。")
            .param("code", "6 位股票代码")
            .param("limit", "integer", false, "返回条数（默认 50，上限 100；按除权日倒序）")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                String code = DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                if (events == null) return "公司事件存储未接入";
                var list = events.events(code);
                if (list == null || list.isEmpty()) return "本地无该码公司事件记录（可 sync_events 同步）";
                int limit = 50;
                Integer raw = args != null ? args.getInt("limit") : null;
                if (raw != null) limit = Math.max(1, Math.min(100, raw));
                var sorted = new ArrayList<>(list);
                sorted.sort((a, b) -> {
                    if (a.exDate() == null) return 1;
                    if (b.exDate() == null) return -1;
                    return b.exDate().compareTo(a.exDate());
                });
                var rows = new ArrayList<Map<String, Object>>();
                for (var e : sorted) {
                    if (rows.size() >= limit) break;
                    var m = new LinkedHashMap<String, Object>();
                    m.put("exDate", e.exDate() != null ? e.exDate().toString() : null);
                    m.put("dividendPerShare", num(e.dividendPerShare()));
                    m.put("perShareBonus", num(e.perShareBonus()));
                    m.put("allotmentRatio", num(e.allotmentRatio()));
                    m.put("allotmentPrice", num(e.allotmentPrice()));
                    m.put("source", e.source());
                    rows.add(m);
                }
                return JsonUtils.toJson(Map.of("code", code, "count", rows.size(), "events", rows));
            })
            .build();
    }

    private ToolDef getIndexQuoteTool() {
        return ToolDef.builder("get_index_quote")
            .description("**查指数行情时用**（只读）：收/开/高/低、当日与近 5/20 日涨跌幅。"
                + "指数代码可用 000300/000905/000906/000001/399001 或带前缀 SH/SZ。")
            .param("code", "string", false, "指数代码（默认沪深300 = 000300）")
            .param("days", "integer", false, "回看交易日（默认 60，上限 250）")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                if (index == null) return "指数行情存储未接入";
                String raw = args != null ? args.getString("code") : null;
                String code;
                try {
                    code = IndexCode.normalize(raw);
                } catch (Exception e) {
                    return e.getMessage();
                }
                int days = 60;
                Integer d = args != null ? args.getInt("days") : null;
                if (d != null) days = Math.max(5, Math.min(250, d));
                var to = TimeUtils.nowCn();
                var bars = index.bars(code, to.minusDays(days * 2L), to);
                if (bars == null || bars.isEmpty()) return "本地无该指数行情（先采集指数 K 线）";
                var last = bars.get(bars.size() - 1);
                var out = new LinkedHashMap<String, Object>();
                out.put("code", code);
                out.put("date", last.date().toString());
                out.put("close", num(last.close()));
                out.put("open", num(last.open()));
                out.put("high", num(last.high()));
                out.put("low", num(last.low()));
                out.put("changePct", pct(last.close(), bars.size() > 1 ? bars.get(bars.size() - 2).close() : null));
                var b5 = at(bars, 5);
                var b20 = at(bars, 20);
                out.put("change5dPct", pct(last.close(), b5 != null ? b5.close() : null));
                out.put("change20dPct", pct(last.close(), b20 != null ? b20.close() : null));
                return JsonUtils.toJson(out);
            })
            .build();
    }

    private static KLineBar at(List<KLineBar> bars, int back) {
        int i = bars.size() - 1 - back;
        return i >= 0 ? bars.get(i) : null;
    }

    private static Double pct(BigDecimal now, BigDecimal before) {
        if (now == null || before == null || before.signum() == 0) return null;
        return now.subtract(before).divide(before, 6, RoundingMode.HALF_UP)
            .multiply(BigDecimal.valueOf(100)).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private static Double num(BigDecimal v) { return v != null ? v.doubleValue() : null; }

    private static List<String> cap(List<String> lines, int max) {
        return lines.size() <= max ? lines : lines.subList(0, max);
    }
}
