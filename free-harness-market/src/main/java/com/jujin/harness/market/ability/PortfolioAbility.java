package com.jujin.harness.market.ability;

import com.jujin.harness.market.TickerNormalizer;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.market.store.AccountStore;
import com.jujin.harness.market.service.AlertService;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.market.KLineBar;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.store.KLineStore;
import com.jujin.harness.market.service.StockInfoEnricher;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 组合能力 — 持仓/成交/现金/自选/预警。
 *
 * <p>审批（autoAllow 覆写）：读全部放行；自选（含价格预警）增删是<b>用户本人会话里的
 * 低风险写操作</b>，显式放行；持仓成交（record_trade）故意不做成工具——真金白银
 * 的动作必须走显式审批/专用界面，绝不在对话里静默发生。
 *
 * <p>账户维度：chat 场景用缺省账户（{@link AccountStore#DEFAULT_ID}）；
 * 多账户管理走 /api/accounts 面，不进对话工具。
 */
public final class PortfolioAbility implements Ability {

    private final AccountStore accounts;
    private final AlertService alerts;
    private final com.jujin.harness.market.service.StockInfoIndex stockIndex;
    private final KLineStore klineStore;

    /** 组合风险取数口（单测注入；不联网）。 */
    interface RiskSource {
        List<AccountStore.Lot> holdings(String account);
        BigDecimal cash(String account);
        List<KLineBar> bars(String code, LocalDate from, LocalDate to);
        String industry(String code);
    }
    private RiskSource riskSource;

    @com.jujin.freeway.ioc.annotation.Inject
    public PortfolioAbility(AccountStore accounts, AlertService alerts,
                            com.jujin.harness.market.service.StockInfoIndex stockIndex,
                            KLineStore klineStore, StockInfoEnricher enricher) {
        this.accounts = accounts;
        this.alerts = alerts;
        this.stockIndex = stockIndex;
        this.klineStore = klineStore;
        this.riskSource = accounts == null ? null : new RiskSource() {
            @Override public List<AccountStore.Lot> holdings(String account) {
                return accounts.holdings(account);
            }
            @Override public BigDecimal cash(String account) { return accounts.cashOf(account); }
            @Override public List<KLineBar> bars(String code, LocalDate from, LocalDate to) {
                return klineStore != null ? klineStore.query(code, from, to) : List.of();
            }
            @Override public String industry(String code) {
                if (enricher == null) return null;
                var c = enricher.peekCache(code);
                return c != null ? c.industry() : null;
            }
        };
    }

    /** 兼容构造（无风险取数口；单测/旧装配）。 */
    public PortfolioAbility(AccountStore accounts, AlertService alerts,
                            com.jujin.harness.market.service.StockInfoIndex stockIndex) {
        this(accounts, alerts, stockIndex, null, null);
    }

    /** 单测工厂：注入风险取数口。 */
    static PortfolioAbility withRiskSource(RiskSource source) {
        return new PortfolioAbility(source);
    }

    private PortfolioAbility(RiskSource source) {
        this.accounts = null;
        this.alerts = null;
        this.stockIndex = null;
        this.klineStore = null;
        this.riskSource = source;
    }

    /** 最新本地收盘（只用于预警参数合理性，不触网）。 */
    private BigDecimal lastClose(String code) {
        if (klineStore == null || code == null) return null;
        try {
            var bars = klineStore.query(code, com.jujin.harness.market.Market.CN,
                com.jujin.harness.market.store.KLineStore.Period.DAILY,
                com.jujin.harness.market.TimeUtils.nowCn().minusDays(15),
                com.jujin.harness.market.TimeUtils.nowCn());
            if (bars == null || bars.isEmpty()) return null;
            return bars.get(bars.size() - 1).close();
        } catch (Exception e) {
            return null;
        }
    }

    /** 新建/修改预警时拒绝方向与现价明显矛盾的参数。 */
    private String alertTargetIssue(String code, BigDecimal target, String direction) {
        BigDecimal price = lastClose(code);
        if (price == null || price.signum() <= 0) return "";
        if ("below".equals(direction) && target.compareTo(price) >= 0) {
            return "跌破目标 " + target.toPlainString() + " 不低于现价 "
                + price.toPlainString() + "，会立即触发";
        }
        if ("above".equals(direction) && target.compareTo(price) <= 0) {
            return "升破目标 " + target.toPlainString() + " 不高于现价 "
                + price.toPlainString() + "，会立即触发";
        }
        return "";
    }

    /** 已存在预警的参数异常提示：距现价过远，通常是录入错误。 */
    private String suspiciousAlert(String code, BigDecimal target, String direction) {
        BigDecimal price = lastClose(code);
        if (price == null || price.signum() <= 0 || target == null) return "";
        BigDecimal ratio = target.divide(price, 2, RoundingMode.HALF_UP);
        boolean wrongSide = "above".equals(direction)
            ? ratio.compareTo(new BigDecimal("0.67")) < 0
            : ratio.compareTo(new BigDecimal("1.5")) > 0;
        if (wrongSide) {
            return "预警目标价与现价方向异常：目标 " + target.toPlainString()
                + " / 现价 " + price.toPlainString() + "（" + ratio + " 倍），可能参数错误";
        }
        return "";
    }

    @Override public String id() { return "portfolio"; }

    @Override public String title() { return "持仓与自选"; }

    @Override public String whenToUse() {
        return "查询持仓/成交记录/现金/自选列表，增删自选股，设置或移除价格预警。"
            + "涉及\"我的持仓\"\"加个自选\"\"到价提醒\"时用。买入卖出不能在对话里执行。";
    }

    /** 读放行；自选（含价格预警）写显式放行（低风险、用户本人意图）；成交不在工具面。 */
    @Override
    public boolean autoAllow(String toolName, boolean readOnly) {
        if (readOnly) return true;
        return toolName.startsWith("watchlist_");
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        var out = new ArrayList<ToolDef>();
        String bound = run != null ? run.get("account", String.class) : null;
        String acct = bound != null && !bound.isBlank() ? bound : AccountStore.DEFAULT_ID;

        out.add(ToolDef.builder("get_portfolio")
            .description("查询当前持仓（各股数量/成本）、现金余额与最近成交记录。")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (accounts == null) return "账户存储不可用";
                var sb = new StringBuilder();
                BigDecimal cash = accounts.cashOf(acct);
                sb.append("现金: ").append(cash == null ? "0" : cash.toPlainString()).append('\n');
                var lots = accounts.holdings(acct);
                if (lots.isEmpty()) {
                    sb.append("持仓: 无\n");
                } else {
                    sb.append("持仓:\n");
                    for (var lot : lots)
                        sb.append("- ").append(lot.code()).append(' ').append(lot.name())
                          .append("  ").append(lot.shares()).append("股 @ ")
                          .append(lot.costBasis().toPlainString()).append('\n');
                }
                var trades = accounts.trades(acct, 10);
                if (!trades.isEmpty()) {
                    sb.append("最近成交（10 条内）:\n");
                    for (var t : trades)
                        sb.append("- ").append(t.date()).append(' ').append(t.decision())
                          .append(' ').append(t.code()).append(' ').append(t.name())
                          .append(' ').append(t.shares()).append("股 @ ")
                          .append(t.price()).append('\n');
                }
                return sb.toString();
            })
            .build());
        out.add(ToolDef.builder("list_watchlist")
            .description("列出当前自选股（代码+名称、关注理由、触发条件、价格预警与是否已触发）。")
            .readOnly().timeoutMs(5_000)
            .executor(args -> {
                if (accounts == null) return "账户存储不可用";
                var items = accounts.watchlistItems(acct);
                if (items.isEmpty()) return "自选为空";
                var alertByCode = new java.util.HashMap<String, AlertService.Alert>();
                if (alerts != null) {
                    for (var a : alerts.list(acct)) alertByCode.put(a.code(), a);
                }
                var sb = new StringBuilder("自选（").append(items.size()).append(" 只）:\n");
                var watchCodes = new java.util.HashSet<String>();
                for (var item : items) watchCodes.add(item.code());
                for (var item : items) {
                    var id = stockName(item.code());
                    sb.append("- ").append(item.code());
                    if (id != null) sb.append(' ').append(id);
                    if (!item.note().isBlank()) sb.append(" — ").append(item.note());
                    sb.append('\n');
                    if (!item.trigger().isBlank())
                        sb.append("  触发: ").append(item.trigger()).append('\n');
                    var alert = alertByCode.get(item.code());
                    if (alert != null) {
                        sb.append("  预警: ").append("above".equals(alert.direction()) ? "升破 " : "跌破 ")
                          .append(alert.targetPrice().toPlainString());
                        if (alert.triggered()) sb.append("（已触发）");
                        sb.append('\n');
                        String suspicious = suspiciousAlert(item.code(), alert.targetPrice(),
                            alert.direction());
                        if (!suspicious.isEmpty()) sb.append("  ⚠ ").append(suspicious).append('\n');
                    }
                    if (item.note().contains("lastDiagnosis=null")
                            || item.note().contains("无历史诊断")) {
                        sb.append("  ⚠ 注记含“无历史诊断”快照，可能已过期；请用最新诊断更新 note。\n");
                    } else if (item.note().contains("PE ") || item.note().contains("PB ")
                            || item.note().contains("现价")) {
                        sb.append("  ⚠ 注记含估值/价格快照，使用前请用最新数据复核。\n");
                    }
                }
                long orphanAlerts = alertByCode.keySet().stream()
                    .filter(c -> !watchCodes.contains(c)).count();
                if (orphanAlerts > 0) {
                    sb.append("另有 ").append(orphanAlerts)
                      .append(" 条价格预警不在自选名单（用 /alerts 查看，建议清理或重新挂到自选）\n");
                }
                return sb.toString();
            })
            .build());
        out.add(ToolDef.builder("watchlist_add")
            .description("把股票加入自选。可一次多只，逗号分隔。可选写关注理由、触发条件与价格预警"
                + "（用户提到「放进自选，因为它…」「到 X 价提醒我」时一并记下）。"
                + "仅当用户本轮明确要求时调用。")
            .param("codes", "6 位代码，逗号分隔（如 600519,000858）")
            .param("note", "string", false, "关注理由（为什么加入）；只写长期逻辑，不要写 lastDiagnosis/现价等易过期快照")
            .param("trigger", "string", false, "触发条件（什么情况需要复核/行动）")
            .param("alertTarget", "string", false, "价格预警目标价（数字；给了就建预警）")
            .param("alertDirection", "string", false, "above(升破)|below(跌破，默认)")
            .timeoutMs(5_000)
            .executor(args -> {
                String raw = args != null ? args.getString("codes") : null;
                var codes = normalize(raw);
                if (codes.isEmpty()) return "codes 缺失或均非法（需 6 位 A 股代码）";
                if (accounts == null) return "账户存储不可用";
                String note = args != null ? args.getString("note") : null;
                String trigger = args != null ? args.getString("trigger") : null;
                if ((note != null && !note.isBlank()) || (trigger != null && !trigger.isBlank()))
                    accounts.watchlistAddWithContext(acct, codes, note, trigger);
                else
                    accounts.watchlistAdd(acct, codes);
                String target = args != null ? args.getString("alertTarget") : null;
                if (target != null && !target.isBlank()) {
                    BigDecimal price;
                    try {
                        price = new BigDecimal(target.strip());
                    } catch (NumberFormatException e) {
                        return "已加入自选，但预警目标价非法: " + target;
                    }
                    String dir = args.getString("alertDirection");
                    if (dir == null || dir.isBlank()) dir = "below";
                    if (!"above".equals(dir) && !"below".equals(dir))
                        return "已加入自选，但 alertDirection 只能是 above|below";
                    for (String c : codes) {
                        String bad = alertTargetIssue(c, price, dir);
                        if (!bad.isEmpty()) return "已加入自选，但预警未创建：" + bad;
                    }
                    if (alerts != null)
                        for (String c : codes)
                            alerts.add(acct, c, stockName(c) != null ? stockName(c) : c, price, dir);
                }
                return "已加入自选: " + String.join(", ", codes);
            })
            .build());
        out.add(ToolDef.builder("watchlist_set_context")
            .description("更新一只自选股的关注理由/触发条件/价格预警（至少给一个；省略=保留原值，"
                + "空字符串=清空）。预警传空 alertTarget 即移除。不改变自选名单。")
            .param("code", "6 位股票代码")
            .param("note", "string", false, "关注理由；只写长期逻辑，不要写 lastDiagnosis/现价等易过期快照")
            .param("trigger", "string", false, "触发条件（可观测/可执行，如「跌破 20 日线」）")
            .param("alertTarget", "string", false, "价格预警目标价（数字；空字符串=移除预警）")
            .param("alertDirection", "string", false, "above(升破)|below(跌破，默认)")
            .timeoutMs(5_000)
            .executor(args -> {
                if (accounts == null) return "账户存储不可用";
                var one = normalize(args != null ? args.getString("code") : null);
                if (one.isEmpty()) return "code 缺失或非法";
                String note = args != null ? args.getString("note") : null;
                String trigger = args != null ? args.getString("trigger") : null;
                String target = args != null ? args.getString("alertTarget") : null;
                if (note == null && trigger == null && target == null)
                    return "note / trigger / alertTarget 至少提供一个（空字符串表示清空）";
                String c = one.iterator().next();
                if (!accounts.watchlistSetContext(acct, c, note, trigger))
                    return "该代码不在自选里: " + c + "（先用 watchlist_add 加入）";
                if (target != null) {
                    if (target.isBlank()) {
                        if (alerts != null) alerts.remove(acct, c);
                    } else {
                        BigDecimal price;
                        try {
                            price = new BigDecimal(target.strip());
                        } catch (NumberFormatException e) {
                            return "已更新语境，但预警目标价非法: " + target;
                        }
                        String dir = args.getString("alertDirection");
                        if (dir == null || dir.isBlank()) dir = "below";
                        if (!"above".equals(dir) && !"below".equals(dir))
                            return "已更新语境，但 alertDirection 只能是 above|below";
                        String bad = alertTargetIssue(c, price, dir);
                        if (!bad.isEmpty()) return "已更新语境，但预警未创建：" + bad;
                        if (alerts != null)
                            alerts.add(acct, c, stockName(c) != null ? stockName(c) : c, price, dir);
                    }
                }
                return "已更新 " + c + " 的自选语境";
            })
            .build());
        out.add(ToolDef.builder("watchlist_remove")
            .description("把股票移出自选。可一次多只，逗号分隔。")
            .param("codes", "6 位代码，逗号分隔")
            .timeoutMs(5_000)
            .executor(args -> {
                String raw = args != null ? args.getString("codes") : null;
                var codes = normalize(raw);
                if (codes.isEmpty()) return "codes 缺失或均非法";
                if (accounts == null) return "账户存储不可用";
                accounts.watchlistRemove(acct, codes);
                if (alerts != null) for (String c : codes) alerts.remove(acct, c);
                return "已移出自选: " + String.join(", ", codes);
            })
            .build());
        out.add(portfolioRiskTool());
        return List.copyOf(out);
    }

    private ToolDef portfolioRiskTool() {
        return ToolDef.builder("portfolio_risk")
            .description("**评估当前组合风险时用**（只读）：持仓权重、盈亏、集中度（top1/top3/HHI）、"
                + "行业暴露、近 60 日年化波动与最大回撤。基于本地日线与持仓，不联网、不下单。")
            .param("account", "string", false, "账户（默认 default）")
            .readOnly().timeoutMs(20_000)
            .executor(args -> {
                if (riskSource == null) return "风险取数口未接入";
                String acct = args != null && args.getString("account") != null
                    ? args.getString("account").strip() : AccountStore.DEFAULT_ID;
                return riskReport(acct);
            })
            .build();
    }

    /** 组合风险计算（纯本地；单测可直接调）。 */
    String riskReport(String account) {
        var lots = riskSource.holdings(account);
        var cash = riskSource.cash(account);
        var today = TimeUtils.nowCn();
        var from = today.minusDays(150);
        var positions = new ArrayList<Map<String, Object>>();
        double invested = 0;
        var returns = new LinkedHashMap<String, Map<String, Double>>();
        var industries = new LinkedHashMap<String, Double>();
        // 同一股票可能有多笔 FIFO 批次；风险指标必须按股票汇总，不能按批次加权。
        var stockMarketValue = new LinkedHashMap<String, Double>();
        for (var lot : lots) {
            var bars = riskSource.bars(lot.code(), from, today);
            Double close = null;
            if (bars != null && !bars.isEmpty()) {
                close = bars.get(bars.size() - 1).close() != null
                    ? bars.get(bars.size() - 1).close().doubleValue() : null;
                var byDate = new LinkedHashMap<String, Double>();
                Double prev = null;
                for (var b : bars) {
                    double c = b.close() != null ? b.close().doubleValue() : 0;
                    if (prev != null && prev != 0) byDate.put(b.date().toString(), c / prev - 1);
                    prev = c;
                }
                returns.put(lot.code(), byDate);
            }
            double mv = close != null ? close * lot.shares() : 0;
            invested += mv;
            stockMarketValue.merge(lot.code(), mv, Double::sum);
            var p = new LinkedHashMap<String, Object>();
            p.put("code", lot.code());
            p.put("name", lot.name());
            p.put("shares", lot.shares());
            p.put("costBasis", lot.costBasis());
            p.put("price", close);
            p.put("marketValue", round(mv));
            if (close != null && lot.costBasis() != null && lot.costBasis().signum() != 0) {
                p.put("pnlPct", round((close - lot.costBasis().doubleValue())
                    / lot.costBasis().doubleValue() * 100));
            }
            String industry = riskSource.industry(lot.code());
            if (industry == null || industry.isBlank()) industry = "未分类";
            p.put("industry", industry);
            positions.add(p);
            industries.merge(industry, mv, Double::sum);
        }
        double cashValue = cash != null ? cash.doubleValue() : 0;
        double total = invested + cashValue;

        var stockWeightsPct = new LinkedHashMap<String, Double>();
        double investedFinal = invested;
        stockMarketValue.forEach((code, mv) ->
            stockWeightsPct.put(code, investedFinal > 0 ? mv / investedFinal * 100 : 0));
        for (var p : positions) {
            double mv = ((Number) p.get("marketValue")).doubleValue();
            p.put("weightPct", round(invested > 0 ? mv / invested * 100 : 0));
        }
        var stockWeights = new ArrayList<>(stockWeightsPct.values());
        stockWeights.sort(Double::compareTo);
        double top1 = stockWeights.isEmpty() ? 0 : stockWeights.get(stockWeights.size() - 1);
        double top3 = 0;
        for (int i = stockWeights.size() - 1; i >= Math.max(0, stockWeights.size() - 3); i--)
            top3 += stockWeights.get(i);
        double hhi = 0;
        for (double w : stockWeights) hhi += (w / 100) * (w / 100);

        var industryPct = new LinkedHashMap<String, Object>();
        double investedTotal = invested;
        industries.forEach((k, v) -> industryPct.put(k,
            round(investedTotal > 0 ? v / investedTotal * 100 : 0)));

        var daily = weightedDailyReturns(returns, stockWeightsPct);
        var out = new LinkedHashMap<String, Object>();
        out.put("account", account);
        out.put("asOf", today.toString());
        out.put("totalValue", round(total));
        out.put("investedValue", round(invested));
        out.put("cashValue", round(cashValue));
        out.put("cashPct", round(total > 0 ? cashValue / total * 100 : 0));
        out.put("positions", positions);
        out.put("concentration", Map.of(
            "top1Pct", round(top1), "top3Pct", round(top3), "hhi", round(hhi)));
        out.put("industryExposure", industryPct);
        out.put("volatility60dPct", round(annualizedVol(daily)));
        out.put("maxDrawdown60dPct", round(maxDrawdown(daily)));
        return com.jujin.freeway.commons.json.JsonUtils.toJson(out);
    }

    private static Map<String, Double> weightedDailyReturns(
            Map<String, Map<String, Double>> returns, Map<String, Double> stockWeightsPct) {
        var dates = new HashSet<String>();
        returns.values().forEach(m -> dates.addAll(m.keySet()));
        var sorted = new ArrayList<>(dates);
        sorted.sort(String::compareTo);
        int keep = Math.max(0, sorted.size() - 60);
        var out = new LinkedHashMap<String, Double>();
        for (int i = keep; i < sorted.size(); i++) {
            String d = sorted.get(i);
            double sum = 0;
            double wsum = 0;
            for (var e : returns.entrySet()) {
                Double r = e.getValue().get(d);
                Double w = stockWeightsPct.get(e.getKey());
                if (r == null || w == null) continue;
                w /= 100.0;
                sum += r * w;
                wsum += w;
            }
            if (wsum > 0) out.put(d, sum / wsum);
        }
        return out;
    }

    private static double annualizedVol(Map<String, Double> daily) {
        if (daily.size() < 2) return 0;
        var vals = daily.values();
        double mean = vals.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        double var = vals.stream().mapToDouble(v -> (v - mean) * (v - mean)).sum()
            / (daily.size() - 1);
        return Math.sqrt(var) * Math.sqrt(252) * 100;
    }

    private static double maxDrawdown(Map<String, Double> daily) {
        double cum = 1;
        double peak = 1;
        double maxDd = 0;
        for (double r : daily.values()) {
            cum *= (1 + r);
            peak = Math.max(peak, cum);
            maxDd = Math.min(maxDd, cum / peak - 1);
        }
        return Math.abs(maxDd) * 100;
    }

    private static double round(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    /** 股票名（查得到就带名字，查不到返回 null）。 */
    private String stockName(String code) {
        var id = stockIndex != null ? stockIndex.getIdentity(code) : null;
        return id != null ? id.name() : null;
    }

    private static List<String> normalize(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        var out = new ArrayList<String>();
        for (String part : raw.split("[,，;；\\s]+")) {
            String norm = TickerNormalizer.normalize(
                part.trim(), com.jujin.harness.market.Market.CN);
            if (!norm.isEmpty() && !out.contains(norm)) out.add(norm);
        }
        return out;
    }
}
