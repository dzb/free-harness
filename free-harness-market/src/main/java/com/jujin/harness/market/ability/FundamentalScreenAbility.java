package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.Market;
import com.jujin.harness.market.service.StockInfoIndex;
import com.jujin.harness.market.store.FinDataEntity;
import com.jujin.harness.market.store.FundamentalsStore;
import com.jujin.harness.market.store.KLineStore;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * 基本面横截面筛选：用本地财报 + 本地最新收盘价筛 PE/PB/成长/ROE。
 *
 * <p>不触网、不做组合回测；用于「低估值 + 成长」这类全市场初筛。估值是
 * 当前价 / 本地 TTM 或最新 BPS 的绝对口径，百分比分位请再用 batch_valuations
 * 对候选项核实。
 */
public final class FundamentalScreenAbility implements Ability {

    private final FundamentalsStore fundamentals;
    private final KLineStore klineStore;
    private final StockInfoIndex stockIndex;

    @Inject
    public FundamentalScreenAbility(FundamentalsStore fundamentals, KLineStore klineStore,
                                    StockInfoIndex stockIndex) {
        this.fundamentals = fundamentals;
        this.klineStore = klineStore;
        this.stockIndex = stockIndex;
    }

    @Override public String id() { return "fundamental-screen"; }
    /** 本地只读筛选：HEAVY 只用于限并发，不需要人工确认。 */
    @Override public boolean autoAllowHeavy(String toolName, boolean readOnly) {
        return "screen_fundamentals".equals(toolName);
    }
    @Override public String title() { return "基本面筛选"; }
    @Override public String whenToUse() {
        return "用户要找低估值、成长、高 ROE、PE/PB 合理的股票，或问「基本面选股/筛选器/PE/PB/股息率」时使用；"
            + "先做全市场本地初筛，再用 batch_valuations 核实估值分位。";
    }

    @Override public List<ToolDef> tools(Bindings run) {
        return List.of(ToolDef.builder("screen_fundamentals").heavy()
            .description("**找低估值/成长/高 ROE/基本面选股/筛选器时用这个**；支持 PE/PB 上限、"
                + "市值、营收/净利同比；基于本地财报与最新收盘价，"
                + "不触网、毫秒到秒级。支持 PE/PB 上限、营收/净利同比下限、ROE 下限、"
                + "市值区间；结果按成长与估值综合排序并截断。估值是绝对 PE/PB，"
                + "需要历史分位时对候选调用 batch_valuations。"
                + "例：低估值成长 → peMax=30,pbMax=5,epsGrowthMin=10,revenueGrowthMin=10,roeMin=10。")
            .param("peMax", "number", false, "PE(TTM) 上限，缺省 40")
            .param("pbMax", "number", false, "PB 上限，缺省 8")
            .param("epsGrowthMin", "number", false, "净利润同比下限（%），可空")
            .param("revenueGrowthMin", "number", false, "营收同比下限（%），可空")
            .param("roeMin", "number", false, "ROE 下限（%），可空")
            .param("marketCapMin", "number", false, "估算总市值下限（亿元），可空")
            .param("marketCapMax", "number", false, "估算总市值上限（亿元），可空")
            .param("limit", "integer", false, "返回条数（默认 10，上限 20）")
            .readOnly().timeoutMs(30_000)
            .executor(args -> screen(args))
            .build());
    }

    private String screen(JsonObject args) {
        if (fundamentals == null || klineStore == null) return "基本面/行情本地库不可用";
        double peMax = num(args, "peMax", 40.0);
        double pbMax = num(args, "pbMax", 8.0);
        Double epsMin = optional(args, "epsGrowthMin");
        Double revenueMin = optional(args, "revenueGrowthMin");
        Double roeMin = optional(args, "roeMin");
        Double capMin = optional(args, "marketCapMin");
        Double capMax = optional(args, "marketCapMax");
        int limit = args != null && args.getInt("limit") != null
            ? Math.max(1, Math.min(20, args.getInt("limit"))) : 10;

        var prices = klineStore.latestTwoCloses(Market.CN, KLineStore.Period.DAILY);
        var all = fundamentals.loadAllRows();
        var hits = new ArrayList<Row>();
        for (var e : all.entrySet()) {
            var price = prices.get(e.getKey());
            if (price == null || price[0] == null || price[0].signum() <= 0) continue;
            var row = latestUnique(e.getValue());
            if (row == null) continue;
            var ttmEps = ttmEps(e.getValue());
            Double pe = ttmEps != null && ttmEps.signum() > 0
                ? price[0].divide(ttmEps, 2, RoundingMode.HALF_UP).doubleValue() : null;
            Double pb = row.bps() != null && row.bps().signum() > 0
                ? price[0].divide(row.bps(), 2, RoundingMode.HALF_UP).doubleValue() : null;
            Double epsGrowth = row.profitYoy() != null ? row.profitYoy().doubleValue() : null;
            Double revenueGrowth = row.revenueYoy() != null ? row.revenueYoy().doubleValue() : null;
            Double roe = row.roe() != null ? row.roe().doubleValue() : null;
            // 市值必须用同一报告期的权益/每股净资产（或净利/EPS）反推股本；
            // 不能用 latest 净利 / TTM EPS，两者报告期不同会把股本算错。
            Double shares = sharesFrom(row);
            Double cap = shares != null
                ? shares * price[0].doubleValue() / 1e8 : null;
            if (pe == null || pe > peMax) continue;
            if (pb == null || pb > pbMax) continue;
            if (epsMin != null && (epsGrowth == null || epsGrowth < epsMin)) continue;
            if (revenueMin != null && (revenueGrowth == null || revenueGrowth < revenueMin)) continue;
            if (roeMin != null && (roe == null || roe < roeMin)) continue;
            if (capMin != null && (cap == null || cap < capMin)) continue;
            if (capMax != null && (cap == null || cap > capMax)) continue;
            var id = stockIndex != null ? stockIndex.getIdentity(e.getKey()) : null;
            if (stockIndex != null && id == null) continue; // 退市/未知代码不进横截面
            if (id != null && com.jujin.harness.market.service.UniverseFilter.isStStock(id.name())) continue;
            hits.add(new Row(e.getKey(), id != null ? id.name() : e.getKey(),
                row.reportDate(), pe, pb, epsGrowth, revenueGrowth, roe, cap,
                score(epsGrowth, revenueGrowth, pe)));
        }
        hits.sort(Comparator.comparingDouble(Row::score).reversed()
            .thenComparing(Row::code));
        if (hits.isEmpty()) return "无符合条件的股票（peMax=" + peMax + ", pbMax=" + pbMax
            + (epsMin != null ? ", epsGrowthMin=" + epsMin : "") + "）。可放宽条件或先用 data_status 检查覆盖。";
        var sb = new StringBuilder("基本面筛选（本地财报+最新收盘，PE/PB 为绝对口径）：\n");
        for (int i = 0; i < Math.min(limit, hits.size()); i++) {
            var r = hits.get(i);
            sb.append(r.code()).append(' ').append(r.name())
              .append(" PE=").append(fmt(r.pe())).append(" PB=").append(fmt(r.pb()))
              .append(" 净利同比=").append(fmt(r.epsGrowth())).append("%")
              .append(" 营收同比=").append(fmt(r.revenueGrowth())).append("%")
              .append(" ROE=").append(fmt(r.roe())).append("%")
              .append(" 市值=").append(fmt(r.marketCapYi())).append("亿")
              .append(" 报告期=").append(r.reportDate()).append('\n');
        }
        if (hits.stream().anyMatch(r -> (r.epsGrowth() != null && Math.abs(r.epsGrowth()) > 1000)
                || (r.revenueGrowth() != null && Math.abs(r.revenueGrowth()) > 1000))) {
            sb.append("注：同比绝对值 >1000% 的异常基数项仅按 ±1000% 计入排序。\n");
        }
        sb.append("source=local:fin_data+kline_daily asOf=")
          .append(com.jujin.harness.market.TimeUtils.nowCn())
          .append("；PE/PB 为绝对口径，历史分位请用 batch_valuations 核实候选。");
        return sb.toString();
    }

    private static double num(JsonObject args, String key, double def) {
        var v = optional(args, key);
        return v != null ? v : def;
    }

    private static Double optional(JsonObject args, String key) {
        if (args == null || args.get(key) == null) return null;
        try { return args.getDouble(key); } catch (Exception e) { return null; }
    }

    /** 同一报告期股本（股）：优先权益/BPS，其次净利/EPS。 */
    /** 排序分：同比做缩尾，避免低基数异常值霸榜；展示仍保留原始值。 */
    private static double score(Double epsGrowth, Double revenueGrowth, Double pe) {
        double growth = capGrowth(epsGrowth) + capGrowth(revenueGrowth);
        return growth - Math.max(0, pe == null ? 0 : pe - 5) * 0.15;
    }

    private static double capGrowth(Double v) {
        if (v == null) return 0;
        return Math.max(-1000.0, Math.min(1000.0, v));
    }

    private static Double sharesFrom(FinDataEntity row) {
        if (row == null) return null;
        if (row.totalEquity() != null && row.bps() != null && row.bps().signum() > 0) {
            double shares = row.totalEquity().doubleValue() / row.bps().doubleValue();
            if (shares > 0) return shares;
        }
        if (row.netProfit() != null && row.eps() != null && row.eps().signum() != 0) {
            double shares = row.netProfit().doubleValue() / row.eps().doubleValue();
            if (shares > 0) return shares;
        }
        return null;
    }

    private static String fmt(Double v) {
        return v == null ? "—" : String.format(java.util.Locale.ROOT, "%.1f", v);
    }

    private static FinDataEntity latestUnique(List<FinDataEntity> rows) {
        if (rows == null || rows.isEmpty()) return null;
        return rows.get(0); // loadAllRows: code 内 report_date/visible_date 降序
    }

    /** 最近四季度单季 EPS 求和；数据不足时回退最新累计 EPS。 */
    private static BigDecimal ttmEps(List<FinDataEntity> rows) {
        if (rows == null || rows.isEmpty()) return null;
        var unique = new LinkedHashMap<LocalDate, FinDataEntity>();
        for (var r : rows) if (r.reportDate() != null) unique.putIfAbsent(r.reportDate(), r);
        var dates = new ArrayList<>(unique.keySet());
        dates.sort(Comparator.naturalOrder());
        var singles = new ArrayList<BigDecimal>();
        BigDecimal prevCum = null; int prevYear = -1;
        for (var d : dates) {
            var r = unique.get(d);
            if (r.eps() == null) { singles.add(null); prevCum = null; prevYear = -1; continue; }
            BigDecimal single = prevYear == d.getYear() && prevCum != null
                ? r.eps().subtract(prevCum) : r.eps();
            singles.add(single); prevCum = r.eps(); prevYear = d.getYear();
        }
        if (singles.size() < 4) return unique.get(dates.get(dates.size() - 1)).eps();
        BigDecimal sum = BigDecimal.ZERO;
        for (int i = singles.size() - 4; i < singles.size(); i++) {
            if (singles.get(i) == null) return null;
            sum = sum.add(singles.get(i));
        }
        return sum;
    }

    private record Row(String code, String name, LocalDate reportDate, Double pe, Double pb,
                       Double epsGrowth, Double revenueGrowth, Double roe, Double marketCapYi,
                       double score) {}
}
