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
        /** 结构化记录（含发布日期与 PDF）；旧实现可返回空，工具会回退文本列表。 */
        default List<com.jujin.harness.market.cache.AnnouncementsCache.Record> records(
                String code, LocalDate asOf) {
            return List.of();
        }
    }
    interface EventSource { List<CorporateEventStore.CorporateEvent> events(String code); }
    interface IndexSource { List<KLineBar> bars(String code, LocalDate from, LocalDate to); }
    interface BarSource { List<KLineBar> bars(String code, LocalDate from, LocalDate to); }

    private final FundamentalsSource fundamentals;
    private final ConsensusSource consensus;
    private final AnnouncementSource announcements;
    private final EventSource events;
    private final IndexSource index;
    private final BarSource bars;

    @com.jujin.freeway.ioc.annotation.Inject
    public FundamentalsAbility(FundamentalsStore fundamentalsStore,
                               ConsensusCache consensusCache,
                               AnnouncementsCache announcementsCache,
                               CorporateEventStore eventStore,
                               IndexKLineStore indexStore,
                               com.jujin.harness.market.store.KLineStore klineStore) {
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
            @Override public List<com.jujin.harness.market.cache.AnnouncementsCache.Record> records(
                    String code, LocalDate asOf) {
                return announcementsCache.queryRecords(code, asOf);
            }
        };
        this.events = eventStore == null ? null : code -> eventStore.events(code, Market.CN);
        this.index = indexStore == null ? null : indexStore::query;
        this.bars = klineStore == null ? null
            : (code, from, to) -> klineStore.query(code, Market.CN, from, to);
    }

    /** 兼容旧装配（无个股 K 线 → 事件研究不可用）。 */
    public FundamentalsAbility(FundamentalsStore fundamentalsStore,
                               ConsensusCache consensusCache,
                               AnnouncementsCache announcementsCache,
                               CorporateEventStore eventStore,
                               IndexKLineStore indexStore) {
        this(fundamentalsStore, consensusCache, announcementsCache, eventStore, indexStore, null);
    }

    /** 单测工厂。 */
    static FundamentalsAbility withSources(FundamentalsSource f, ConsensusSource c,
                                           AnnouncementSource a, EventSource e, IndexSource i) {
        return new FundamentalsAbility(f, c, a, e, i, null);
    }

    /** 单测工厂（事件研究需要个股 K 线）。 */
    static FundamentalsAbility withBars(FundamentalsSource f, EventSource e,
                                        IndexSource i, BarSource b) {
        return new FundamentalsAbility(f, null, null, e, i, b);
    }

    private FundamentalsAbility(FundamentalsSource f, ConsensusSource c,
                                AnnouncementSource a, EventSource e, IndexSource i,
                                BarSource b) {
        this.fundamentals = f;
        this.consensus = c;
        this.announcements = a;
        this.events = e;
        this.index = i;
        this.bars = b;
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
        out.add(dcfTool());
        out.add(eventStudyTool());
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

    /**
     * DCF 估值 — 显式假设的现金流折现 + WACC × 永续增速敏感性。
     *
     * <p>只做计算不做数据推断：FCF/折现率/增速由调用方给出（可从
     * {@code get_financials} 的经营现金流出发，但资本开支需自行估计）。
     * 输出每位价值、股权价值、上行空间与敏感性表；不写"合理价"这类结论。
     */
    private ToolDef dcfTool() {
        return ToolDef.builder("dcf_valuation")
            .description("**DCF 估值计算器**（只读）：给定自由现金流、增速、WACC、永续增速、"
                + "净负债与股本，输出每股内在价值、股权价值、对现价的上行空间，以及"
                + "WACC×永续增速敏感性表。金额单位统一用亿元，比率为百分数（10 表示 10%）。"
                + "假设由你给出；工具不替用户判断假设是否合理。")
            .param("fcf", "number", true, "基期自由现金流（亿元，可为负）")
            .param("growth", "number", true, "明确期 FCF 增速（%，如 12）")
            .param("discount", "number", true, "折现率/WACC（%，如 9）")
            .param("terminalGrowth", "number", false, "永续增速（%，默认 2.5）")
            .param("years", "integer", false, "明确期年数（默认 5，1–10）")
            .param("netDebt", "number", false, "净负债=有息负债-现金（亿元，默认 0；净现金传负数）")
            .param("shares", "number", true, "总股本（亿股）")
            .param("price", "number", false, "现价（元）；给出时计算上行空间")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (args == null) return "参数缺失";
                Double fcf = numArg(args, "fcf");
                Double growth = numArg(args, "growth");
                Double discount = numArg(args, "discount");
                Double shares = numArg(args, "shares");
                if (fcf == null || growth == null || discount == null || shares == null)
                    return "缺少必填参数：fcf / growth / discount / shares";
                double g = growth / 100.0;
                double r = discount / 100.0;
                double tg = (numArg(args, "terminalGrowth") != null
                    ? numArg(args, "terminalGrowth") : 2.5) / 100.0;
                int years = intArg(args, "years", 5, 1, 10);
                double netDebt = numArg(args, "netDebt") != null ? numArg(args, "netDebt") : 0.0;
                if (shares <= 0) return "shares 必须 > 0";
                if (r <= tg) return "折现率必须高于永续增速（当前 " + pct2(r) + " ≤ " + pct2(tg) + "）";
                if (g <= -1) return "growth 不能 ≤ -100%";

                double value = dcfPerShare(fcf, g, r, tg, years, netDebt, shares);
                if (!Double.isFinite(value)) return "估值计算溢出，请检查假设";
                var sb = new StringBuilder("# DCF 估值\n");
                sb.append("假设: FCF=").append(fmt2(fcf)).append(" 亿, 增速=").append(pct1(g))
                  .append(", WACC=").append(pct1(r)).append(", 永续=").append(pct1(tg))
                  .append(", 明确期=").append(years).append(" 年, 净负债=").append(fmt2(netDebt))
                  .append(" 亿, 股本=").append(fmt2(shares)).append(" 亿股\n");
                double equity = value * shares;
                sb.append("每股价值: **").append(fmt2(value)).append(" 元**");
                Double price = numArg(args, "price");
                if (price != null && price > 0) {
                    sb.append("；现价 ").append(fmt2(price)).append("，上行空间 ")
                      .append(pct1(value / price - 1))
                      .append(price > value ? "（现价高于 DCF 值）" : "（现价低于 DCF 值）");
                }
                sb.append("\n股权价值: ").append(fmt2(equity)).append(" 亿元\n");
                sb.append("\n## 敏感性（每股价值，元）\n");
                var tgs = new double[]{tg - 0.005, tg, tg + 0.005};
                sb.append("| WACC \\ 永续 |");
                for (double t : tgs) sb.append(' ').append(pct1(t)).append(" |");
                sb.append("\n|---|").append("---|".repeat(tgs.length)).append("\n");
                for (double dr : new double[]{-0.02, -0.01, 0, 0.01, 0.02}) {
                    double rr = r + dr;
                    if (rr <= 0) continue;
                    sb.append("| ").append(pct1(rr)).append(" |");
                    for (double t : tgs) {
                        sb.append(' ').append(rr > t
                            ? fmt2(dcfPerShare(fcf, g, rr, t, years, netDebt, shares)) : "—")
                          .append(" |");
                    }
                    sb.append('\n');
                }
                sb.append("\n注：DCF 对假设高度敏感；本结果不构成投资建议。");
                return sb.toString();
            })
            .build();
    }

    private static double dcfPerShare(double fcf, double g, double r, double tg,
                                      int years, double netDebt, double shares) {
        double pv = 0;
        double f = fcf;
        for (int t = 1; t <= years; t++) {
            f *= (1 + g);
            pv += f / Math.pow(1 + r, t);
        }
        double tv = f * (1 + tg) / (r - tg);
        double ev = pv + tv / Math.pow(1 + r, years);
        return (ev - netDebt) / shares;
    }

    /**
     * 事件研究 — 指定事件日后的异常收益（个股日收益 − 基准日收益）与事件窗口 CAR。
     *
     * <p>事件日取"事件日期当天或之后第一个共同交易日"（公告常在收盘后/周末发布）；
     * 只用本地日线，不触网。事件窗口不足（前后数据缺失）的事件被跳过并在结果中计数。
     */
    private ToolDef eventStudyTool() {
        return ToolDef.builder("event_study")
            .description("**研究公告/财报等事件的市场反应时用**（只读）：给定事件日期，"
                + "计算事件窗口内的异常收益 AAR 与累计异常收益 CAAR（个股日收益 − 基准日收益）。"
                + "本地日线计算；事件日按首个交易日对齐，窗口数据不足的事件会跳过并计数。")
            .param("code", "6 位股票代码")
            .param("events", "array", true, "事件日期数组（YYYY-MM-DD，1–10 个）")
            .param("preDays", "integer", false, "事件前窗口（交易日，默认 5，0–20）")
            .param("postDays", "integer", false, "事件后窗口（交易日，默认 10，0–30）")
            .param("benchmark", "string", false, "基准指数（默认 SH000300，可传 000300/000905 等）")
            .readOnly().timeoutMs(15_000)
            .executor(args -> {
                if (bars == null) return "个股 K 线未接入";
                String code = DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                var arr = args != null ? args.getArray("events") : null;
                if (arr == null || arr.size() == 0) return "events 参数缺失（日期数组）";
                if (arr.size() > 10) return "events 最多 10 个";
                int pre = intArg(args, "preDays", 5, 0, 20);
                int post = intArg(args, "postDays", 10, 0, 30);
                String benchRaw = args != null ? args.getString("benchmark") : null;
                String bench;
                try {
                    bench = IndexCode.normalize(benchRaw);
                } catch (IllegalArgumentException e) {
                    return e.getMessage();
                }
                if (index == null) return "指数 K 线未接入，无法计算异常收益";

                var events = new ArrayList<LocalDate>();
                for (int i = 0; i < arr.size(); i++) {
                    String raw = arr.getString(i);
                    try {
                        events.add(LocalDate.parse(raw));
                    } catch (Exception e) {
                        return "非法事件日期: " + raw + "（需 YYYY-MM-DD）";
                    }
                }

                double[] aar = new double[pre + post + 1];
                double[] caar = new double[pre + post + 1];
                var perEventCar = new ArrayList<Double>();
                int skipped = 0;
                var notes = new ArrayList<String>();
                for (var event : events) {
                    long span = (pre + post + 6L) * 2;
                    var from = event.minusDays(span);
                    var to = event.plusDays(span);
                    var stock = bars.bars(code, from, to);
                    var idx = index.bars(bench, from, to);
                    if (stock == null || stock.isEmpty() || idx == null || idx.isEmpty()) {
                        skipped++;
                        continue;
                    }
                    var benchClose = new java.util.HashMap<LocalDate, Double>();
                    for (var b : idx) benchClose.put(b.date(), b.close().doubleValue());
                    var common = new ArrayList<KLineBar>();
                    for (var b : stock)
                        if (benchClose.containsKey(b.date())) common.add(b);
                    common.sort(java.util.Comparator.comparing(KLineBar::date));
                    int t0 = -1;
                    for (int i = 0; i < common.size(); i++) {
                        if (!common.get(i).date().isBefore(event)) { t0 = i; break; }
                    }
                    if (t0 < 0 || t0 - pre - 1 < 0 || t0 + post >= common.size()) {
                        skipped++;
                        if (t0 >= 0) notes.add(event + " 窗口数据不足");
                        continue;
                    }
                    double car = 0;
                    for (int off = -pre; off <= post; off++) {
                        int i = t0 + off;
                        double sr = ret(common.get(i).close(), common.get(i - 1).close());
                        double br = ret(benchClose.get(common.get(i).date()),
                            benchClose.get(common.get(i - 1).date()));
                        double ar = sr - br;
                        aar[off + pre] += ar;
                        car += ar;
                    }
                    perEventCar.add(car);
                }
                int n = perEventCar.size();
                if (n == 0) {
                    return "没有可用事件（本地日线不足或指数无数据）；跳过 " + skipped + " 个";
                }
                double cum = 0;
                for (int i = 0; i < aar.length; i++) {
                    aar[i] /= n;
                    cum += aar[i];
                    caar[i] = cum;   // 从窗口首日开始累计，不是逐 offset 平均
                }
                double avgCar = perEventCar.stream().mapToDouble(Double::doubleValue).average().orElse(0);
                var sb = new StringBuilder("事件研究 code=").append(code)
                    .append(" benchmark=").append(bench)
                    .append(" window=[").append(-pre).append(',').append('+').append(post).append("]")
                    .append(" events=").append(n).append('/').append(events.size());
                if (skipped > 0) sb.append("（跳过 ").append(skipped).append("）");
                sb.append("\n\n| offset | AAR% | CAAR% |\n|---:|---:|---:|\n");
                for (int off = -pre; off <= post; off++) {
                    sb.append("| ").append(off > 0 ? "+" + off : String.valueOf(off))
                      .append(" | ").append(pct2(aar[off + pre]))
                      .append(" | ").append(pct2(caar[off + pre])).append(" |\n");
                }
                sb.append("\n平均事件窗口 CAR: ").append(pct2(avgCar)).append("（n=").append(n).append("）");
                for (var note : notes.subList(0, Math.min(5, notes.size())))
                    sb.append("\n注: ").append(note);
                sb.append("\n说明：AAR=个股日收益−基准日收益；CAAR 从窗口首日累计；"
                    + "事件日=事件日期当天或之后第一个交易日。");
                return sb.toString();
            })
            .build();
    }

    private static double ret(BigDecimal now, BigDecimal prev) {
        if (now == null || prev == null || prev.signum() == 0) return 0;
        return now.doubleValue() / prev.doubleValue() - 1;
    }

    private static double ret(Double now, Double prev) {
        if (now == null || prev == null || prev == 0) return 0;
        return now / prev - 1;
    }

    private static Double numArg(com.jujin.freeway.commons.json.JsonObject args, String key) {
        try {
            return args.getDouble(key);
        } catch (Exception e) {
            return null;
        }
    }

    private static int intArg(com.jujin.freeway.commons.json.JsonObject args, String key,
                              int def, int min, int max) {
        try {
            Integer v = args.getInt(key);
            return v == null ? def : Math.max(min, Math.min(max, v));
        } catch (Exception e) {
            return def;
        }
    }

    private static String pct1(double v) { return String.format(java.util.Locale.ROOT, "%.1f%%", v * 100); }
    private static String pct2(double v) { return String.format(java.util.Locale.ROOT, "%.2f%%", v * 100); }
    private static String fmt2(double v) { return String.format(java.util.Locale.ROOT, "%.2f", v); }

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
            .description("**查公司公告/投资者关系纪要时用**（只读）：检索本地缓存的巨潮披露记录，"
                + "可按关键词、类别（category=ir 只看投资者关系活动/调研/业绩说明会）与回看天数过滤。"
                + "结构化结果带发布日期与 PDF 原文链接；为空时说明本地未缓存。")
            .param("code", "6 位股票代码")
            .param("query", "string", false, "关键词（标题/类型包含匹配；省略则返回最近记录）")
            .param("category", "string", false, "all（默认）| ir（投资者关系活动记录/调研/业绩说明会）")
            .param("days", "integer", false, "回看天数（默认 0=不限，上限 3650）")
            .param("limit", "integer", false, "返回条数（默认 10，上限 30）")
            .readOnly().timeoutMs(10_000)
            .executor(args -> {
                String code = DataUtils.codeArg(args);
                if (code == null) return "code 参数缺失或非法";
                if (announcements == null) return "公告缓存未接入";
                int limit = 10;
                Integer raw = args != null ? args.getInt("limit") : null;
                if (raw != null) limit = Math.max(1, Math.min(30, raw));
                int days = 0;
                Integer rawDays = args != null ? args.getInt("days") : null;
                if (rawDays != null) days = Math.max(0, Math.min(3650, rawDays));
                String q = args != null ? args.getString("query") : null;
                String category = args != null ? args.getString("category") : null;
                boolean irOnly = "ir".equalsIgnoreCase(category != null ? category.strip() : "");
                var now = TimeUtils.nowCn();
                LocalDate cutoff = days > 0 ? now.minusDays(days) : LocalDate.MIN;

                var records = announcements.records(code, now);
                if (records != null && !records.isEmpty()) {
                    var hits = new ArrayList<com.jujin.harness.market.cache.AnnouncementsCache.Record>();
                    for (var r : records) {
                        if (r.publishDate() != null && r.publishDate().isBefore(cutoff)) continue;
                        if (irOnly && !isIrRecord(r.title(), r.type())) continue;
                        if (q != null && !q.isBlank()
                            && !(r.title() + " " + r.type()).toLowerCase()
                                .contains(q.strip().toLowerCase())) continue;
                        hits.add(r);
                        if (hits.size() >= limit) break;
                    }
                    if (hits.isEmpty())
                        return "公告缓存中无匹配" + (irOnly ? "（category=ir）" : "")
                            + (q != null && !q.isBlank() ? ": " + q : "");
                    String asOf = announcements.latest(code).map(LocalDate::toString).orElse("—");
                    var sb = new StringBuilder();
                    sb.append(irOnly ? "投资者关系纪要" : "公告")
                      .append("（截至 ").append(asOf).append("，共 ").append(hits.size()).append(" 条）:");
                    for (var r : hits) {
                        sb.append("\n- ").append(r.publishDate() != null ? r.publishDate() : "—")
                          .append(" [").append(r.type()).append("] ").append(r.title());
                        if (r.pdf() != null && !r.pdf().isBlank())
                            sb.append("\n  PDF: ").append(r.pdf());
                    }
                    return sb.toString();
                }

                // 旧缓存行没有结构化字段 → 回退文本列表（不含 PDF/发布日期）
                if (irOnly) return "本地无该码投资者关系纪要缓存（采集后才会有）";
                var lines = announcements.recent(code, now);
                if (lines == null || lines.isEmpty()) return "本地无该码公告缓存（采集后才会有）";
                var hits = new ArrayList<String>();
                for (String line : lines) {
                    if (q == null || q.isBlank()
                        || line.toLowerCase().contains(q.strip().toLowerCase())) {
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

    /** 投资者关系活动记录/机构调研/业绩说明会 — 巨潮公告标题或类型命中即算。 */
    private static boolean isIrRecord(String title, String type) {
        String s = (title != null ? title : "") + " " + (type != null ? type : "");
        return s.contains("投资者关系活动") || s.contains("调研")
            || s.contains("业绩说明会");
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

    private static Double num(BigDecimal v) { return v != null ? v.doubleValue() : null; }

    private static List<String> cap(List<String> lines, int max) {
        return lines.size() <= max ? lines : lines.subList(0, max);
    }
}
