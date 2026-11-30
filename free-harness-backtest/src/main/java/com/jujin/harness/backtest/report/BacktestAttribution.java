package com.jujin.harness.backtest.report;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 收益归因 — 把回测净盈亏拆到个股（已实现 + 未实现），费用单列。
 *
 * <p>恒等式（对账用）：{@code netPnl = realizedTotal + unrealizedTotal - feesTotal}。
 * {@code unexplained} 是浮点/记录取整后的残差，正常应接近 0；若明显偏离，
 * 说明归因账本与净值记录不一致，应视为回测结果的可信度警告而不是正常波动。
 *
 * <p>只解释"钱从哪来"，不解释"为什么"：择时/行业/因子归因需要逐日基准与暴露数据，
 * 不在本账本的职责内。
 */
public record BacktestAttribution(
    List<Entry> byCode,
    double realizedTotal,
    double unrealizedTotal,
    double feesTotal,
    double netPnl,
    double unexplained
) {

    /** 单只股票的贡献（金额，元）。 */
    public record Entry(String code, String name, double realized, double unrealized,
                        double total, double shareOfNetPnl) {}

    public static final BacktestAttribution EMPTY =
        new BacktestAttribution(List.of(), 0, 0, 0, 0, 0);

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("byCode", byCode.stream().map(e -> {
            var row = new LinkedHashMap<String, Object>();
            row.put("code", e.code());
            row.put("name", e.name());
            row.put("realized", round2(e.realized()));
            row.put("unrealized", round2(e.unrealized()));
            row.put("total", round2(e.total()));
            row.put("shareOfNetPnl", round4(e.shareOfNetPnl()));
            return row;
        }).toList());
        m.put("realizedTotal", round2(realizedTotal));
        m.put("unrealizedTotal", round2(unrealizedTotal));
        m.put("feesTotal", round2(feesTotal));
        m.put("netPnl", round2(netPnl));
        m.put("unexplained", round2(unexplained));
        return m;
    }

    /** 紧凑文本（工具/日志）— 前 N 只按贡献绝对值排序。 */
    public String toText(int limit) {
        if (byCode.isEmpty()) return "归因: 无持仓记录";
        var sb = new StringBuilder("收益归因（净盈亏 ").append(round2(netPnl))
            .append(" = 已实现 ").append(round2(realizedTotal))
            .append(" + 未实现 ").append(round2(unrealizedTotal))
            .append(" - 费用 ").append(round2(feesTotal)).append("）\n");
        int n = 0;
        for (var e : byCode) {
            if (n++ >= Math.max(1, limit)) break;
            sb.append("- ").append(e.code());
            if (e.name() != null && !e.name().isBlank()) sb.append(' ').append(e.name());
            sb.append(": ").append(round2(e.total()));
            if (e.realized() != 0) sb.append("（已实现 ").append(round2(e.realized())).append("）");
            sb.append('\n');
        }
        if (Math.abs(unexplained) > 1) {
            sb.append("⚠️ 归因残差 ").append(round2(unexplained))
              .append("（账本与净值不一致，结果可信度需复核）\n");
        }
        return sb.toString();
    }

    static double round2(double v) { return Math.round(v * 100) / 100.0; }
    static double round4(double v) { return Math.round(v * 10000) / 10000.0; }
}
