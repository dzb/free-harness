package com.jujin.harness.market.service;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.client.FundamentalsClient;
import com.jujin.harness.market.http.HttpClientFacade;
import com.jujin.harness.market.store.CorporateEventStore;
import com.jujin.harness.market.store.FinDataEntity;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 估值历史与分位 — {@code get_valuation_history} 工具的数据引擎。
 *
 * <p>2026-11-16 接线断裂修复：云南白药 quick 诊断中 PM 明确要求
 * "PE 近5年25%分位、股息率≥4%"，但全工程没有任何工具能给出这两类证据，
 * PM 被迫用 4 轮新闻搜索绕路找股价，最终证据缺口降级。本服务把本地已有的
 * fin_data 财报序列 × K 线价格拼成估值历史，一次给出：
 *
 * <ul>
 *   <li><b>PE-TTM</b>：现价 ÷ TTM EPS（单季分解口径与
 *       {@code FundamentalsClient.computeTtmEps} 一致——累计→单季→滚动4季）</li>
 *   <li><b>PB</b>：现价 ÷ 最新 BPS</li>
 *   <li><b>5 年分位</b>：月末采样（≈60 点）中低于当前值的比例</li>
 *   <li><b>股息率</b>：近 12 个月除权记录每股派息合计 ÷ 现价（本地 corporate_events + 东财分红明细）</li>
 * </ul>
 *
 * <p><b>送转摊薄校正</b>：前复权价是当前股本口径，历史 EPS/BPS 是当时股本口径，
 * 直接相除会在送转年份产生台阶失真。对每个财报期除以扩股倍数
 * {@code Π(1 + 送转比例/10)}（除权日 > 披露日的记录）折算到当前口径；
 * 分红派息对 BPS 的温和侵蚀不做校正（全序列同向小扰动，输出注明口径）。
 */
public final class ValuationService {

    private static final Logger LOG = LoggerFactory.getLogger(ValuationService.class);

    // 2026-12-07：datacenter-web 主域名持续超时；使用可用域名，避免估值批量调用等 10s。
    private static final String DIVIDEND_URL =
        "https://datacenter.eastmoney.com/api/data/v1/get";

    private final QuoteService quotes;
    private final FundamentalsStore finData;
    private final KLineStore klineStore;
    private final CorporateEventStore eventStore;
    private final HttpClientFacade http;

    @com.jujin.freeway.ioc.annotation.Inject
    public ValuationService(QuoteService quotes, FundamentalsStore finData,
                            KLineStore klineStore, CorporateEventStore eventStore,
                            HttpClientFacade http) {
        this.quotes = quotes;
        this.finData = finData;
        this.klineStore = klineStore;
        this.eventStore = eventStore;
        this.http = http;
    }

    /** 分红除权记录（东财 RPT_SHAREBONUS_DET 实测字段）。 */
    record CorpAction(LocalDate exDate, BigDecimal perShareCash, BigDecimal perShareExpand) { }

    /**
     * 估值快照。任何一层缺数据都诚实降级（字段 null + note 说明），不猜数。
     *
     * @param years 回看年数（缺省 5）
     */
    public Valuation snapshot(String code, int years) throws IOException, InterruptedException {
        var quote = quotes.snapshot(code);   // 腾讯→新浪回退链
        BigDecimal price = quote != null ? quote.curPrice() : null;
        String priceSource = quote != null ? quote.source() : "无";

        var actions = fetchCorpActions(code);

        // ── TTM EPS 序列（本地财报分解，publish_date 对齐防未来函数）──
        var rows = finData.queryRows(code);
        var ttmSeries = ttmSeries(rows, actions);
        var bpsSeries = bpsSeries(rows, actions);

        // ── 月末采样价（QFQ，当前股本口径）──
        var monthEnds = monthEndPrices(code, years);

        BigDecimal peNow = null, pbNow = null;
        BigDecimal currentEps = latestTtm(ttmSeries);
        if (price != null) {
            if (currentEps != null && currentEps.signum() > 0)
                peNow = price.divide(currentEps, 2, RoundingMode.HALF_UP);
            BigDecimal bps = latestBps(bpsSeries);
            if (bps != null && bps.signum() > 0)
                pbNow = price.divide(bps, 2, RoundingMode.HALF_UP);
        }

        Double pePct = peNow != null ? percentile(peNow, peSeries(monthEnds, ttmSeries)) : null;
        Double pbPct = pbNow != null ? percentile(pbNow, pbSeries(monthEnds, bpsSeries)) : null;

        // ── 股息率：近 12 个月每股派息 ÷ 现价（本地事件 + 东财明细合并）──
        var dividend = rollingDividendYield(actions, com.jujin.harness.market.TimeUtils.nowCn(), price);
        BigDecimal divYield = dividend.yieldPct();
        int divCount = dividend.count();

        return new Valuation(code, price, priceSource,
            peNow, pePct, pePct != null ? range(peSeries(monthEnds, ttmSeries)) : null,
            pbNow, pbPct, pbPct != null ? range(pbSeries(monthEnds, bpsSeries)) : null,
            divYield, divCount,
            monthEnds.size(), note(rows.size(), ttmSeries.size(), actions.size(),
                currentEps != null && currentEps.signum() <= 0));
    }

    /** 批量估值：4 路并发；单只失败以 note 标记，不中断其它股票。 */
    public List<Valuation> snapshotBatch(List<String> codes, int years) {
        if (codes == null || codes.isEmpty()) return List.of();
        var valid = codes.stream().filter(c -> c != null && !c.isBlank())
            .distinct().toList();
        var futures = new ArrayList<BatchFuture>(valid.size());
        var permits = new java.util.concurrent.Semaphore(4); // 东方财富/行情源限流
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (String code : valid) {
                futures.add(new BatchFuture(code, executor.submit(() -> {
                    permits.acquire();
                    try {
                        return snapshot(code, years);
                    } catch (Exception e) {
                        return new Valuation(code, null, "无", null, null, null, null, null, null,
                            null, 0, 0, "估值失败: "
                                + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
                    } finally {
                        permits.release();
                    }
                })));
            }
            var out = new ArrayList<Valuation>(futures.size());
            for (var bf : futures) {
                try { out.add(bf.future().get()); }
                catch (Exception e) {
                    out.add(new Valuation(bf.code(), null, "无", null, null, null,
                        null, null, null, null, 0, 0, "估值任务失败: " + e.getMessage()));
                }
            }
            return out;
        }
    }

    private record BatchFuture(String code, java.util.concurrent.Future<Valuation> future) {}

    public record Valuation(
        String code, BigDecimal price, String priceSource,
        BigDecimal peTtm, Double pePercentile, BigDecimal[] peRange,
        BigDecimal pb, Double pbPercentile, BigDecimal[] pbRange,
        BigDecimal dividendYield, int dividendCount12m,
        int samplePoints, String note) { }

    private static String note(int reportCount, int ttmCount, int actionCount,
                               boolean currentTtmNonPositive) {
        var sb = new StringBuilder();
        if (reportCount == 0) sb.append("本地无财报序列（fin_data 未采集）");
        else if (ttmCount < 8) sb.append("财报历史不足 2 年，分位参考性有限（").append(ttmCount).append(" 个 TTM 点）");
        else sb.append("口径：本地财报×前复权价，已校正送转摊薄；未计回购/增发/派息对 BPS 的侵蚀");
        if (currentTtmNonPositive) sb.append("；最新 TTM EPS≤0，当前 PE 不适用");
        if (actionCount > 0) sb.append("；除权记录 ").append(actionCount).append(" 条");
        return sb.toString();
    }

    // ═══════════════════════════════════════════════════════════════
    // TTM / BPS 序列
    // ═══════════════════════════════════════════════════════════════

    record DatedEps(LocalDate effectiveFrom, BigDecimal value) { }

    /**
     * 财报累计 EPS → 单季 → TTM 序列。生效日 = 披露日（缺失时 report+90d 兜底）。
     * 每个点的 TTM 值已做送转折算（除以该披露时点之后的累计扩股倍数）。
     */
    private List<DatedEps> ttmSeries(List<FinDataEntity> rows, List<CorpAction> actions) {
        // 累计 → 单季（与 computeTtmEps 同款分解）
        var quarters = new ArrayList<BigDecimal>();
        BigDecimal prevCum = null;
        int prevYear = -1;
        for (var r : rows) {
            if (r.eps() == null) { quarters.add(null); prevCum = null; prevYear = -1; continue; }
            int y = r.reportDate().getYear();
            BigDecimal single;
            if (prevYear == y && prevCum != null)
                single = r.eps().subtract(prevCum);          // 同年累计差 = 单季
            else
                single = r.eps();                            // Q1 / 年份切换 → 本身即单季
            quarters.add(single);
            prevCum = r.eps();
            prevYear = y;
        }
        // 滚动 4 季 → TTM（亏损单季合法——负 EPS 参与求和，只拒数据缺失）
        var out = new ArrayList<DatedEps>();
        for (int i = 3; i < rows.size(); i++) {
            BigDecimal ttm = BigDecimal.ZERO;
            boolean ok = true;
            for (int k = i - 3; k <= i; k++) {
                var q = quarters.get(k);
                if (q == null) { ok = false; break; }
                ttm = ttm.add(q);
            }
            if (!ok) continue;
            LocalDate eff = rows.get(i).publishDate() != null
                ? rows.get(i).publishDate()
                : rows.get(i).reportDate().plusDays(90);
            out.add(new DatedEps(eff, adjustForExpansions(ttm, eff, actions)));
        }
        out.sort(Comparator.comparing(DatedEps::effectiveFrom));
        return out;
    }

    /** 各财报期 BPS（时点值，非累计），同样送转折算。 */
    private List<DatedEps> bpsSeries(List<FinDataEntity> rows, List<CorpAction> actions) {
        var out = new ArrayList<DatedEps>();
        for (var r : rows) {
            if (r.bps() == null) continue;
            LocalDate eff = r.publishDate() != null ? r.publishDate() : r.reportDate().plusDays(90);
            out.add(new DatedEps(eff, adjustForExpansions(r.bps(), eff, actions)));
        }
        out.sort(Comparator.comparing(DatedEps::effectiveFrom));
        return out;
    }

    /** 最新 TTM（含亏损）；PE 是否适用由调用方按 signum 判断，不能回退旧正值。 */
    private static BigDecimal latestTtm(List<DatedEps> series) {
        return series.isEmpty() ? null : series.get(series.size() - 1).value();
    }

    /** 披露后每 10 送转 X 股 → 每股扩为 1+X；多次事件必须连乘，不能相加。 */
    static BigDecimal adjustForExpansions(BigDecimal value, LocalDate effective,
                                          List<CorpAction> actions) {
        if (value == null || effective == null || actions == null) return value;
        BigDecimal factor = BigDecimal.ONE;
        for (var a : actions) {
            if (a.exDate() != null && a.perShareExpand() != null
                    && a.exDate().isAfter(effective)) {
                factor = factor.multiply(BigDecimal.ONE.add(a.perShareExpand()));
            }
        }
        return factor.compareTo(BigDecimal.ONE) > 0
            ? value.divide(factor, 4, RoundingMode.HALF_UP) : value;
    }

    private static BigDecimal latestBps(List<DatedEps> series) {
        return series.isEmpty() ? null : series.get(series.size() - 1).value();
    }

    // ═══════════════════════════════════════════════════════════════
    // 月末采样与分位
    // ═══════════════════════════════════════════════════════════════

    /** 近 N 年月末（每月最后交易日）QFQ 收盘价——后月覆盖前月，每个 YearMonth 留最后一根。 */
    private List<KLineBar> monthEndPrices(String code, int years) {
        LocalDate to = com.jujin.harness.market.TimeUtils.nowCn();
        LocalDate from = to.minusYears(years);
        try {
            var bars = klineStore.query(code, from, to, KLineStore.ADJUST_QFQ);
            var byMonth = new java.util.LinkedHashMap<java.time.YearMonth, KLineBar>();
            for (var b : bars) {
                if (b.close() == null || b.close().signum() == 0) continue;
                byMonth.put(java.time.YearMonth.from(b.date()), b);
            }
            return new ArrayList<>(byMonth.values());
        } catch (Exception e) {
            LOG.warn("monthEndPrices {} failed: {}", code, e.getMessage());
            return List.of();
        }
    }

    /** 采样点 PE 序列：月末价 ÷ 当时已披露的 TTM EPS（负值/缺失跳过）。 */
    private List<BigDecimal> peSeries(List<KLineBar> monthEnds, List<DatedEps> ttm) {
        var out = new ArrayList<BigDecimal>();
        for (var b : monthEnds) {
            var eps = effective(ttm, b.date());
            if (eps == null || eps.signum() <= 0) continue;
            out.add(b.close().divide(eps, 2, RoundingMode.HALF_UP));
        }
        return out;
    }

    private List<BigDecimal> pbSeries(List<KLineBar> monthEnds, List<DatedEps> bps) {
        var out = new ArrayList<BigDecimal>();
        for (var b : monthEnds) {
            var v = effective(bps, b.date());
            if (v == null || v.signum() <= 0) continue;
            out.add(b.close().divide(v, 2, RoundingMode.HALF_UP));
        }
        return out;
    }

    /** 生效区间覆盖 d 的最新值（effectiveFrom ≤ d）。 */
    private static BigDecimal effective(List<DatedEps> series, LocalDate d) {
        BigDecimal found = null;
        for (var e : series) {
            if (!e.effectiveFrom().isAfter(d)) found = e.value();
            else break;
        }
        return found;
    }

    /** 当前值在历史序列中的分位（0-100，低于当前值的样本占比）。 */
    private static Double percentile(BigDecimal current, List<BigDecimal> series) {
        var positives = series.stream().filter(v -> v.signum() > 0).toList();
        if (current == null || positives.size() < 5) return null;
        long below = positives.stream().filter(v -> v.compareTo(current) < 0).count();
        return Math.round(below * 1000.0 / positives.size()) / 10.0;
    }

    private static BigDecimal[] range(List<BigDecimal> series) {
        if (series.isEmpty()) return null;
        var sorted = series.stream().filter(v -> v.signum() > 0).sorted().toList();
        if (sorted.isEmpty()) return null;
        return new BigDecimal[]{ sorted.get(0), sorted.get(sorted.size() - 1) };
    }

    // ═══════════════════════════════════════════════════════════════
    // 分红除权记录（本地 corporate_events + 东财 datacenter，字段实测 2026-11-16）
    // ═══════════════════════════════════════════════════════════════

    /**
     * 分红/送转事件：本地 corporate_events（含手动/东财/hithink）优先，
     * 与东财 RPT_SHAREBONUS_DET 历史记录合并。东财接口只返回"实施分配"的年度
     * 记录，2026-09-24 这类中期分红在接口里缺失——只查远端会把 12 个月股息率算少。
     */
    private List<CorpAction> fetchCorpActions(String code) {
        LocalDate cutoff = com.jujin.harness.market.TimeUtils.nowCn().minusYears(8);
        var local = localCorpActions(code, cutoff);
        var remote = remoteCorpActions(code, cutoff);
        return mergeCorpActions(local, remote, cutoff);
    }

    private List<CorpAction> localCorpActions(String code, LocalDate cutoff) {
        try {
            var out = new ArrayList<CorpAction>();
            for (var e : eventStore.events(code, Market.CN)) {
                if (e.exDate() == null || e.exDate().isBefore(cutoff)) continue;
                var expand = e.perShareBonus() != null && e.perShareBonus().signum() > 0
                    ? e.perShareBonus() : null;
                out.add(new CorpAction(e.exDate(), e.dividendPerShare(), expand));
            }
            return out;
        } catch (Exception e) {
            LOG.warn("localCorpActions {} failed: {}", code, e.getMessage());
            return List.of();
        }
    }

    /**
     * 拉取该股 8 年内已实施的除权记录。
     * PRETAX_BONUS_RMB/BONUS_RATIO/IT_RATIO 均为"每10股"口径 → ÷10 折每股。
     */
    private List<CorpAction> remoteCorpActions(String code, LocalDate cutoff) {
        var out = new ArrayList<CorpAction>();
        try {
            String filter = "(SECURITY_CODE=\"" + URLEncoder.encode(code, StandardCharsets.UTF_8)
                + "\")(ASSIGN_PROGRESS=\"实施分配\")";
            String url = DIVIDEND_URL
                + "?reportName=RPT_SHAREBONUS_DET"
                + "&columns=EX_DIVIDEND_DATE,PRETAX_BONUS_RMB,BONUS_RATIO,IT_RATIO"
                + "&filter=" + URLEncoder.encode(filter, StandardCharsets.UTF_8)
                + "&pageNumber=1&pageSize=60&sortColumns=EX_DIVIDEND_DATE&sortTypes=-1"
                + "&source=WEB&client=WEB";
            var req = HttpRequest.newBuilder().uri(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("User-Agent", com.jujin.harness.market.DataUtils.UA)
                .header("Referer", "https://data.eastmoney.com/").GET().build();
            var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) return out;
            JsonObject root = JsonUtils.parseObject(resp.body());
            if (root == null) return out;
            JsonObject result = root.getObject("result");
            if (result == null) return out;
            JsonArray data = result.getArray("data");
            if (data == null) return out;
            for (int i = 0; i < data.size(); i++) {
                var r = data.getObject(i);
                if (r == null) continue;
                LocalDate ex = parseDate(r.getString("EX_DIVIDEND_DATE"));
                if (ex == null || ex.isBefore(cutoff)) continue;
                var cash = ratio10(r.getBigDecimal("PRETAX_BONUS_RMB"));
                var expand = BigDecimal.ZERO
                    .add(nz(ratio10(r.getBigDecimal("BONUS_RATIO"))))
                    .add(nz(ratio10(r.getBigDecimal("IT_RATIO"))));
                out.add(new CorpAction(ex, cash, expand.signum() > 0 ? expand : null));
            }
            out.sort(Comparator.comparing(CorpAction::exDate));
        } catch (Exception e) {
            LOG.warn("fetchCorpActions {} failed: {}", code, e.getMessage());
        }
        return out;
    }

    /** 按 ex_date 合并：本地已核验记录覆盖远端同日的现金/送转字段；缺失字段补全。 */
    static List<CorpAction> mergeCorpActions(List<CorpAction> local, List<CorpAction> remote,
                                             LocalDate cutoff) {
        var byDate = new java.util.TreeMap<LocalDate, CorpAction>();
        if (remote != null) {
            for (var a : remote) {
                if (a == null || a.exDate() == null || a.exDate().isBefore(cutoff)) continue;
                byDate.put(a.exDate(), a);
            }
        }
        if (local != null) {
            for (var a : local) {
                if (a == null || a.exDate() == null || a.exDate().isBefore(cutoff)) continue;
                var old = byDate.get(a.exDate());
                byDate.put(a.exDate(), old == null ? a : mergeOne(a, old));
            }
        }
        return new ArrayList<>(byDate.values());
    }

    private static CorpAction mergeOne(CorpAction preferred, CorpAction fallback) {
        var cash = preferred.perShareCash() != null && preferred.perShareCash().signum() > 0
            ? preferred.perShareCash() : fallback.perShareCash();
        var expand = preferred.perShareExpand() != null && preferred.perShareExpand().signum() > 0
            ? preferred.perShareExpand() : fallback.perShareExpand();
        return new CorpAction(preferred.exDate(), cash, expand);
    }

    /** 近 12 个月现金分红合计 ÷ 现价；只计已到除权日、现金额 > 0 的记录。 */
    static DividendWindow rollingDividendYield(List<CorpAction> actions, LocalDate asOf,
                                               BigDecimal price) {
        if (price == null || price.signum() <= 0 || actions == null) {
            return new DividendWindow(null, 0);
        }
        LocalDate cutoff = asOf.minusMonths(12);
        BigDecimal cash = BigDecimal.ZERO;
        int count = 0;
        for (var a : actions) {
            if (a == null || a.exDate() == null) continue;
            if (a.exDate().isBefore(cutoff) || a.exDate().isAfter(asOf)) continue;
            if (a.perShareCash() == null || a.perShareCash().signum() <= 0) continue;
            cash = cash.add(a.perShareCash());
            count++;
        }
        if (cash.signum() <= 0) return new DividendWindow(null, 0);
        return new DividendWindow(cash.multiply(BigDecimal.valueOf(100))
            .divide(price, 2, RoundingMode.HALF_UP), count);
    }

    record DividendWindow(BigDecimal yieldPct, int count) { }

    private static BigDecimal ratio10(Object v) {
        if (v == null) return BigDecimal.ZERO;
        try {
            BigDecimal d = v instanceof BigDecimal b ? b
                : v instanceof Number n ? BigDecimal.valueOf(n.doubleValue())
                : new BigDecimal(v.toString().strip());
            return d.divide(BigDecimal.TEN, 6, RoundingMode.HALF_UP);
        } catch (NumberFormatException e) { return BigDecimal.ZERO; }
    }

    private static BigDecimal nz(BigDecimal v) { return v != null ? v : BigDecimal.ZERO; }

    private static LocalDate parseDate(String s) {
        if (s == null || s.length() < 10) return null;
        try { return LocalDate.parse(s.substring(0, 10)); }
        catch (Exception e) { return null; }
    }
}
